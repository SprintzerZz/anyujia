package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.bx.implatform.bench.BenchRuntimeConfig;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.TimeUnit;

/**
 * Redis is the retryable staging area. A row stays in Redis until MySQL has accepted it.
 * Explicit message ids make a retry after a crash between commit and acknowledgement safe.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrivateMessageBatchStore {

    private static final int BATCH_SIZE = 500;
    /** 单次调度最多连续写多久，积压时持续排空，又不长时间占用批量锁 */
    private static final long FLUSH_BUDGET_MILLIS = 1000;
    private static final long CODE_NO_ID_COUNTER = 0;
    private static final long CODE_ID_OVERFLOW = -1;
    private static final long CODE_NO_SEQ = -2;
    /**
     * KEYS: id 计数器、待写 hash、待写 id zset、会话序号、会话最大 id；ARGV: 去掉结尾 } 的消息 JSON、最大 id 过期秒数。
     * 序号拼回 JSON，保证暂存副本与分配结果一致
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
    private final RedisTemplate<String, Object> redisTemplate;

    private void initializeCounter() {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_ID_INIT);
        lock.lock();
        try {
            RLock batchLock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
            batchLock.lock();
            try {
                if (!Boolean.TRUE.equals(redis.hasKey(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER))) {
                    // 归档会把旧消息移出主表，计数器必须同时参考归档表，避免 id 回退后重复
                    Long maxDbId = jdbc.queryForObject("SELECT GREATEST(" +
                            "(SELECT COALESCE(MAX(id), 0) FROM im_private_message), " +
                            "(SELECT COALESCE(MAX(id), 0) FROM im_private_message_archive))", Long.class);
                    long maxId = maxDbId == null ? 0 : maxDbId;
                    Set<String> pendingIds = redis.opsForZSet().range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, -1);
                    if (pendingIds != null) {
                        for (String pendingId : pendingIds) {
                            maxId = Math.max(maxId, Long.parseLong(pendingId));
                        }
                    }
                    redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, Long.toString(maxId));
                }
            } finally {
                batchLock.unlock();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 原子地分配消息 id 和会话序号并暂存；seqInitializer 在会话序号缓存缺失时从库恢复
     */
    public void enqueueNew(PrivateMessage message, String seqKey, String maxIdKey, long maxIdTtlSeconds,
                           Runnable seqInitializer) {
        List<String> keys = List.of(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, seqKey, maxIdKey);
        message.setId(null);
        message.setSeqNo(null);
        String json = JSON.toJSONString(message);
        String prefix = json.length() > 2 ? json.substring(0, json.length() - 1) + "," : "{";
        String ttl = Long.toString(maxIdTtlSeconds);
        for (int attempt = 0; attempt < 3; attempt++) {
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
        throw new IllegalStateException("无法分配私聊消息 ID，或 ID 已超出客户端可精确表示的范围");
    }

    public PrivateMessage findPending(Long id) {
        Object json = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING, id.toString());
        if (json == null) {
            return null;
        }
        PrivateMessage message = JSON.parseObject(json.toString(), PrivateMessage.class);
        message.setId(id);
        return message;
    }

    /** 是否仍有尚未刷盘的私聊暂存消息，供缺口补拉在无暂存时跳过分布式锁和刷盘开销。 */
    public boolean hasPending() {
        Long count = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
        return count != null && count > 0;
    }

    public Long getSeqValue(String seqKey) {
        String val = redis.opsForValue().get(seqKey);
        return parseLong(val);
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
        if (StrUtil.isBlank(raw)) {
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
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lock.lock();
        try {
            PrivateMessage message = findPending(id);
            if (message == null) {
                return false;
            }
            message.setStatus(status);
            redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, id.toString(), JSON.toJSONString(message));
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
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        long deadline = System.currentTimeMillis() + FLUSH_BUDGET_MILLIS;
        // 每批之间释放锁，让回执、撤回等操作有机会插入
        while (System.currentTimeMillis() < deadline) {
            if (!lock.tryLock()) {
                return;
            }
            int flushed;
            try {
                flushed = flushBatch();
            } catch (Exception e) {
                log.error("私聊消息批量入库失败，待写消息保留以便重试", e);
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
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lock.lock();
        try {
            Long count = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
            for (long i = 0; count != null && i < (count + BATCH_SIZE - 1) / BATCH_SIZE; i++) {
                if (flushBatch() == 0) {
                    break;
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The staged copy is updated under the batch lock before MySQL, so a concurrent flush either inserts the
     * delivered state or has already inserted the row that the following UPDATE then changes.
     */
    public void markDelivered(Collection<Long> ids) {
        markDelivered(ids, null);
    }

    /**
     * 客户端回执只能确认发给自己的消息，recvId 非空时额外校验接收方
     */
    public void markDelivered(Collection<Long> ids, Long recvId) {
        if (ids.isEmpty()) {
            return;
        }
        if (recvId != null) {
            markDeliveredByReceiver(Map.of(recvId, ids));
            return;
        }
        List<Object> fields = ids.stream().map(String::valueOf).collect(Collectors.toList());
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lock.lock();
        try {
            updateStagedToDelivered(fields, null);
        } finally {
            lock.unlock();
        }
        String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
        List<Object> args = new ArrayList<>(ids.size() + 2);
        args.add(MessageStatus.DELIVERED.code());
        args.add(MessageStatus.PENDING.code());
        args.addAll(ids);
        jdbc.update("UPDATE im_private_message SET status=? WHERE status=? AND id IN (" + placeholders + ")",
                args.toArray());
    }

    /**
     * 一批回执（可能来自多个接收者）只加一次锁、一次 HMGET/HMSET、一条 UPDATE；每个 id 只对其接收者生效
     */
    public void markDeliveredByReceiver(Map<Long, ? extends Collection<Long>> idsByRecv) {
        Map<Long, Long> recvById = new HashMap<>();
        idsByRecv.forEach((recvId, ids) -> ids.forEach(id -> recvById.putIfAbsent(id, recvId)));
        if (recvById.isEmpty()) {
            return;
        }
        List<Object> fields = recvById.keySet().stream().map(String::valueOf).collect(Collectors.toList());
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lock.lock();
        try {
            updateStagedToDelivered(fields, recvById);
        } finally {
            lock.unlock();
        }
        List<Map.Entry<Long, Long>> pairs = new ArrayList<>(recvById.entrySet());
        for (int from = 0; from < pairs.size(); from += BATCH_SIZE) {
            List<Map.Entry<Long, Long>> chunk = pairs.subList(from, Math.min(from + BATCH_SIZE, pairs.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "(?,?)"));
            List<Object> args = new ArrayList<>(chunk.size() * 2 + 2);
            args.add(MessageStatus.DELIVERED.code());
            args.add(MessageStatus.PENDING.code());
            for (Map.Entry<Long, Long> pair : chunk) {
                args.add(pair.getKey());
                args.add(pair.getValue());
            }
            jdbc.update("UPDATE im_private_message SET status=? WHERE status=? AND (id,recv_id) IN ("
                    + placeholders + ")", args.toArray());
        }
    }

    /** Caller holds the batch lock. recvById == null skips the receiver check. */
    private void updateStagedToDelivered(List<Object> fields, Map<Long, Long> recvById) {
        List<Object> staged = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
        Map<String, String> updates = new HashMap<>();
        for (int i = 0; i < fields.size(); i++) {
            Object json = staged.get(i);
            if (json == null) {
                continue;
            }
            PrivateMessage message = JSON.parseObject(json.toString(), PrivateMessage.class);
            if (recvById != null
                    && !recvById.get(Long.valueOf(fields.get(i).toString())).equals(message.getRecvId())) {
                continue;
            }
            if (MessageStatus.PENDING.code().equals(message.getStatus())) {
                message.setStatus(MessageStatus.DELIVERED.code());
                updates.put(fields.get(i).toString(), JSON.toJSONString(message));
            }
        }
        if (!updates.isEmpty()) {
            redis.opsForHash().putAll(RedisKey.IM_PRIVATE_MESSAGE_PENDING, updates);
        }
    }

    public void markRead(Long sendId, Long recvId, Long lastId, Long messageId) {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lock.lock();
        try {
            String key = StrUtil.join(":", RedisKey.IM_PRIVATE_READED_POSITION, sendId, recvId);
            Object position = redisTemplate.opsForValue().get(key);
            if (position != null && Long.parseLong(position.toString()) >= messageId) {
                return;
            }
            jdbc.update("UPDATE im_private_message SET status=? WHERE send_id=? AND recv_id=? " +
                            "AND id>? AND id<=? AND status<>?", MessageStatus.READED.code(), sendId,
                    recvId, lastId, messageId, MessageStatus.RECALL.code());
            redisTemplate.opsForValue().set(key, messageId, Constant.MAX_OFFLINE_MESSAGE_DAYS, TimeUnit.DAYS);
        } finally {
            lock.unlock();
        }
    }

    /** Returns the number of rows written. */
    private int flushBatch() {
            Set<String> ids = redis.opsForZSet().range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, BATCH_SIZE - 1);
            if (ids == null || ids.isEmpty()) {
                return 0;
            }
            List<Object> fields = new ArrayList<>(ids);
            List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
            List<PrivateMessage> messages = new ArrayList<>(ids.size());
            for (int i = 0; i < fields.size(); i++) {
                Object json = payloads.get(i);
                if (json == null) {
                    throw new IllegalStateException("私聊待写消息缺少内容: " + fields.get(i));
                }
                PrivateMessage message = JSON.parseObject(json.toString(), PrivateMessage.class);
                message.setId(Long.valueOf(fields.get(i).toString()));
                messages.add(message);
            }
            List<String> readKeys = messages.stream().map(message -> StrUtil.join(":",
                    RedisKey.IM_PRIVATE_READED_POSITION, message.getSendId(), message.getRecvId()))
                    .collect(Collectors.toList());
            List<Object> positions = redisTemplate.opsForValue().multiGet(readKeys);
            for (int i = 0; i < messages.size(); i++) {
                PrivateMessage message = messages.get(i);
                if (MessageStatus.RECALL.code().equals(message.getStatus())) {
                    continue;
                }
                Object position = positions == null ? null : positions.get(i);
                if (position != null && message.getId() <= Long.parseLong(position.toString())) {
                    message.setStatus(MessageStatus.READED.code());
                }
            }
            if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeInsertMs > 0) {
                sleepQuietly(BenchRuntimeConfig.holdFlushBeforeInsertMs);
            }
            insertBatch(messages);
            if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeAckMs > 0) {
                sleepQuietly(BenchRuntimeConfig.holdFlushBeforeAckMs);
            }
            redis.execute(ACK, List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                    RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS), ids.toArray());
            BenchRuntimeConfig.recordPrivateBatch(messages.size());
            return messages.size();
    }

    private void sleepQuietly(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void insertBatch(List<PrivateMessage> messages) {
        String values = String.join(",", java.util.Collections.nCopies(messages.size(), "(?,?,?,?,?,?,?,?,?,?,?)"));
        String sql = "INSERT INTO im_private_message " +
                "(id,local_id,seq_no,send_id,recv_id,conv_key,content,type,status,send_time,ref_house_id) VALUES " +
                values + " ON DUPLICATE KEY UPDATE id=id";
        List<Object> args = new ArrayList<>(messages.size() * 11);
        for (PrivateMessage message : messages) {
            args.add(message.getId());
            args.add(message.getLocalId());
            args.add(message.getSeqNo());
            args.add(message.getSendId());
            args.add(message.getRecvId());
            args.add(message.getConvKey());
            args.add(message.getContent());
            args.add(message.getType());
            args.add(message.getStatus());
            args.add(new Timestamp(message.getSendTime().getTime()));
            args.add(message.getRefHouseId());
        }
        jdbc.update(sql, args.toArray());
    }
}
