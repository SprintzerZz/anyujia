package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.implatform.bench.BenchRuntimeConfig;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.GroupMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 群聊消息写前暂存与定时批量入库（与 PrivateMessageBatchStore 对称）。
 * Redis 作为可重试的暂存区：同一段 Lua 原子分配全局消息 id、群内 seq_no、写入待落库 Hash/ZSet 并刷新群 maxId，
 * 消除按群分布式锁与逐条同步 INSERT 瓶颈；显式主键 + ON DUPLICATE KEY UPDATE 保证崩溃重试幂等。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GroupMessageBatchStore {

    private static final int BATCH_SIZE = 500;
    /** 单次调度最多连续写多久，积压时持续排空，又不长时间占用批量锁 */
    private static final long FLUSH_BUDGET_MILLIS = 1000;
    private static final long CODE_NO_ID_COUNTER = 0;
    private static final long CODE_ID_OVERFLOW = -1;
    private static final long CODE_NO_SEQ = -2;

    /**
     * KEYS: id 计数器、待写 hash、待写 id zset、群序号、群最大 id；ARGV: 去掉结尾 } 的消息 JSON、最大 id 过期秒数。
     * 序号拼回 JSON，保证暂存副本与分配结果一致。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ENQUEUE = new DefaultRedisScript<>(
            "if redis.call('EXISTS', KEYS[1]) == 0 then return {0, 0} end; " +
                    "if redis.call('EXISTS', KEYS[4]) == 0 then return {-2, 0} end; " +
                    "if tonumber(redis.call('GET', KEYS[1])) >= 9007199254740991 then return {-1, 0} end; " +
                    "local id=redis.call('INCR', KEYS[1]); local seq=redis.call('INCR', KEYS[4]); " +
                    "local member=string.format('%.0f', id); " +
                    "redis.call('HSET', KEYS[2], member, ARGV[1] .. '\"seqNo\":' .. string.format('%.0f', seq) .. '}'); " +
                    "redis.call('ZADD', KEYS[3], id, member); " +
                    "redis.call('SET', KEYS[5], member, 'EX', ARGV[2]); return {id, seq}", List.class);

    private static final DefaultRedisScript<Long> ACK = new DefaultRedisScript<>(
            "for i=1,#ARGV do redis.call('HDEL', KEYS[1], ARGV[i]); " +
                    "redis.call('ZREM', KEYS[2], ARGV[i]); end; return #ARGV", Long.class);

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final RedissonClient redisson;

    private void initializeCounter() {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_GROUP_MESSAGE_ID_INIT);
        lock.lock();
        try {
            RLock batchLock = redisson.getLock(RedisKey.IM_LOCK_GROUP_MESSAGE_BATCH);
            batchLock.lock();
            try {
                if (!Boolean.TRUE.equals(redis.hasKey(RedisKey.IM_GROUP_MESSAGE_ID_COUNTER))) {
                    // 归档会把旧消息移出主表，计数器必须同时参考归档表，避免 id 回退后重复
                    Long maxDbId = jdbc.queryForObject("SELECT GREATEST(" +
                            "(SELECT COALESCE(MAX(id), 0) FROM im_group_message), " +
                            "(SELECT COALESCE(MAX(id), 0) FROM im_group_message_archive))", Long.class);
                    long maxId = maxDbId == null ? 0 : maxDbId;
                    Set<String> pendingIds = redis.opsForZSet().range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, -1);
                    if (pendingIds != null) {
                        for (String pendingId : pendingIds) {
                            maxId = Math.max(maxId, Long.parseLong(pendingId));
                        }
                    }
                    redis.opsForValue().set(RedisKey.IM_GROUP_MESSAGE_ID_COUNTER, Long.toString(maxId));
                }
            } finally {
                batchLock.unlock();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 使用 StringRedisTemplate 初始化群序号，确保 Redis 存储纯数字字符串以兼容 Lua INCR。
     */
    public void initSeqIfAbsent(String seqKey, long currentMaxSeqNo) {
        redis.opsForValue().setIfAbsent(seqKey, Long.toString(currentMaxSeqNo));
    }

    public boolean hasSeqKey(String seqKey) {
        return Boolean.TRUE.equals(redis.hasKey(seqKey));
    }

    public Long incrementSeq(String seqKey) {
        return redis.opsForValue().increment(seqKey, 1L);
    }

    /**
     * 原子地分配群消息 id 和群内序号并暂存；seqInitializer 在群序号缓存缺失时从库恢复。
     */
    public void enqueueNew(GroupMessage message, String seqKey, String maxIdKey, long maxIdTtlSeconds,
                           Runnable seqInitializer) {
        List<String> keys = List.of(RedisKey.IM_GROUP_MESSAGE_ID_COUNTER, RedisKey.IM_GROUP_MESSAGE_PENDING,
                RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, seqKey, maxIdKey);
        message.setId(null);
        message.setSeqNo(null);
        String json = JSON.toJSONString(message);
        String prefix = json.length() > 2 ? json.substring(0, json.length() - 1) + "," : "{";
        String ttl = Long.toString(maxIdTtlSeconds);
        for (int attempt = 0; attempt < 4; attempt++) {
            List<?> result = redis.execute(ENQUEUE, keys, prefix, ttl);
            long code = result == null || result.isEmpty() ? CODE_ID_OVERFLOW : ((Number) result.get(0)).longValue();
            if (code > 0) {
                message.setId(code);
                message.setSeqNo(((Number) result.get(1)).longValue());
                return;
            }
            if (code == CODE_NO_ID_COUNTER) {
                initializeCounter();
            } else if (code == CODE_NO_SEQ) {
                seqInitializer.run();
            } else {
                break;
            }
        }
        throw new IllegalStateException("无法分配群聊消息 ID，或 ID 已超出客户端可精确表示的范围");
    }

    public GroupMessage findPending(Long id) {
        Object json = redis.opsForHash().get(RedisKey.IM_GROUP_MESSAGE_PENDING, id.toString());
        if (json == null) {
            return null;
        }
        GroupMessage message = JSON.parseObject(json.toString(), GroupMessage.class);
        message.setId(id);
        return message;
    }

    /** 返回当前仍在暂存区中最小的消息 ID，用于回执刷新等读库操作判断是否需要先排空暂存区。 */
    public Long findMinPendingId() {
        Set<String> min = redis.opsForZSet().range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, 0);
        if (min == null || min.isEmpty()) {
            return null;
        }
        return Long.valueOf(min.iterator().next());
    }

    /** 是否仍有尚未刷盘的群聊暂存消息，供缺口补拉在无暂存时跳过分布式锁和刷盘开销。 */
    public boolean hasPending() {
        Long count = redis.opsForZSet().zCard(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS);
        return count != null && count > 0;
    }

    public Long getSeqValue(String seqKey) {
        return parseLong(redis.opsForValue().get(seqKey));
    }

    public List<Long> multiGetSeqValues(List<String> seqKeys) {
        if (seqKeys == null || seqKeys.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> values = redis.opsForValue().multiGet(seqKeys);
        List<Long> result = new ArrayList<>(seqKeys.size());
        for (int i = 0; i < seqKeys.size(); i++) {
            String raw = (values != null && i < values.size()) ? values.get(i) : null;
            result.add(parseLong(raw));
        }
        return result;
    }

    private Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Returns false when the writer already committed and removed the staged record. */
    public boolean updatePendingStatus(Long id, Integer status) {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_GROUP_MESSAGE_BATCH);
        lock.lock();
        try {
            GroupMessage message = findPending(id);
            if (message == null) {
                return false;
            }
            message.setStatus(status);
            redis.opsForHash().put(RedisKey.IM_GROUP_MESSAGE_PENDING, id.toString(), JSON.toJSONString(message));
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Scheduled(fixedDelay = 100)
    public void flush() {
        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdBatchFlush) {
            return;
        }
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_GROUP_MESSAGE_BATCH);
        long deadline = System.currentTimeMillis() + FLUSH_BUDGET_MILLIS;
        // 每批之间释放锁，让撤回、读前刷盘等操作有机会插入
        while (System.currentTimeMillis() < deadline) {
            if (!lock.tryLock()) {
                return;
            }
            int flushed;
            try {
                flushed = flushBatch();
            } catch (Exception e) {
                log.error("群聊消息批量入库失败，待写消息保留以便重试", e);
                return;
            } finally {
                lock.unlock();
            }
            if (flushed < BATCH_SIZE) {
                return;
            }
        }
    }

    /** A read endpoint flushes first so it cannot skip an acknowledged but unpersisted id. */
    public void flushPending() {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_GROUP_MESSAGE_BATCH);
        lock.lock();
        try {
            Long count = redis.opsForZSet().zCard(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS);
            for (long i = 0; count != null && i < (count + BATCH_SIZE - 1) / BATCH_SIZE; i++) {
                if (flushBatch() == 0) {
                    break;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /** Returns the number of rows written. */
    private int flushBatch() {
        Set<String> ids = redis.opsForZSet().range(RedisKey.IM_GROUP_MESSAGE_PENDING_IDS, 0, BATCH_SIZE - 1);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Object> fields = new ArrayList<>(ids);
        List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_GROUP_MESSAGE_PENDING, fields);
        List<GroupMessage> messages = new ArrayList<>(ids.size());
        for (int i = 0; i < fields.size(); i++) {
            Object json = payloads.get(i);
            if (json == null) {
                throw new IllegalStateException("群聊待写消息缺少内容: " + fields.get(i));
            }
            GroupMessage message = JSON.parseObject(json.toString(), GroupMessage.class);
            message.setId(Long.valueOf(fields.get(i).toString()));
            messages.add(message);
        }
        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeInsertMs > 0) {
            sleepQuietly(BenchRuntimeConfig.holdFlushBeforeInsertMs);
        }
        insertBatch(messages);
        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeAckMs > 0) {
            sleepQuietly(BenchRuntimeConfig.holdFlushBeforeAckMs);
        }
        redis.execute(ACK, List.of(RedisKey.IM_GROUP_MESSAGE_PENDING,
                RedisKey.IM_GROUP_MESSAGE_PENDING_IDS), ids.toArray());
        BenchRuntimeConfig.recordGroupBatch(messages.size());
        return messages.size();
    }

    private void sleepQuietly(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void insertBatch(List<GroupMessage> messages) {
        String values = String.join(",", Collections.nCopies(messages.size(), "(?,?,?,?,?,?,?,?,?,?,?,?,?)"));
        String sql = "INSERT INTO im_group_message " +
                "(id,local_id,group_id,seq_no,send_id,send_nick_name,content,at_user_ids,receipt,receipt_ok,type,status,send_time) VALUES " +
                values + " ON DUPLICATE KEY UPDATE id=id";
        List<Object> args = new ArrayList<>(messages.size() * 13);
        for (GroupMessage message : messages) {
            args.add(message.getId());
            args.add(message.getLocalId());
            args.add(message.getGroupId());
            args.add(message.getSeqNo());
            args.add(message.getSendId());
            args.add(message.getSendNickName() == null ? "" : message.getSendNickName());
            args.add(message.getContent());
            args.add(message.getAtUserIds());
            args.add(Boolean.TRUE.equals(message.getReceipt()));
            args.add(Boolean.TRUE.equals(message.getReceiptOk()));
            args.add(message.getType());
            args.add(message.getStatus());
            args.add(new Timestamp(message.getSendTime().getTime()));
        }
        jdbc.update(sql, args.toArray());
    }
}
