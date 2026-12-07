package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.enums.MessageStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 已读游标存储与异步落库组件：
 * 1. 私聊/群聊已读水位线均通过 Redis Lua 原子推进，保证幂等与单调不回退；
 * 2. 私聊已读不再阻塞在全局批量入库锁上，而是合并写入脏集合后异步批量更新 MySQL；
 * 3. 群聊已读位置异步批量落库 im_group_read_position，缓存缺失时自动回源恢复；
 * 4. 群聊回执变更按群合并到待推送队列，由后台定时任务按时间窗口聚合推送。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReadPositionStore {

    private static final int PRIVATE_FLUSH_BATCH = 200;
    private static final int GROUP_FLUSH_BATCH = 500;
    private static final int GROUP_RECEIPT_POP_BATCH = 100;
    private static final long GROUP_LOADED_TTL_HOURS = 24;

    /**
     * 私聊已读游标原子推进 + 脏区间合并。
     * KEYS[1]: im:readed:private:position:{sendId}:{recvId}
     * KEYS[2]: im:readed:private:dirty
     * ARGV[1]: newId
     * ARGV[2]: ttlSeconds
     * ARGV[3]: pairField ("sendId:recvId")
     * ARGV[4]: fallbackOldId（缓存缺失时由调用方提供的基准下界，通常 >= 0）
     * 返回: {advanced(0/1), oldId, newId}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ADVANCE_PRIVATE = new DefaultRedisScript<>(
            "local oldVal = redis.call('GET', KEYS[1]); " +
                    "local oldId = oldVal and tonumber(oldVal) or tonumber(ARGV[4]); " +
                    "local newId = tonumber(ARGV[1]); " +
                    "if newId <= oldId then return {0, oldId, oldId} end; " +
                    "redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2]); " +
                    "local dirty = redis.call('HGET', KEYS[2], ARGV[3]); " +
                    "local minOld = oldId; " +
                    "if dirty then " +
                    "  local sep = string.find(dirty, ':'); " +
                    "  if sep then " +
                    "    local prevOld = tonumber(string.sub(dirty, 1, sep - 1)); " +
                    "    if prevOld and prevOld < minOld then minOld = prevOld end; " +
                    "  end; " +
                    "end; " +
                    "redis.call('HSET', KEYS[2], ARGV[3], string.format('%.0f:%s', minOld, ARGV[1])); " +
                    "return {1, oldId, newId}", List.class);

    /**
     * 私聊脏区间条件清理：若当前脏区间的目标 newId <= flushedNewId 则直接删除，
     * 否则将下界推进到 flushedNewId，避免覆盖并发写入的更大游标。
     * KEYS[1]: im:readed:private:dirty
     * ARGV[1]: pairField
     * ARGV[2]: flushedNewId
     */
    private static final DefaultRedisScript<Long> ACK_PRIVATE_DIRTY = new DefaultRedisScript<>(
            "local dirty = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "if not dirty then return 0 end; " +
                    "local sep = string.find(dirty, ':'); " +
                    "if not sep then redis.call('HDEL', KEYS[1], ARGV[1]); return 1 end; " +
                    "local curNew = tonumber(string.sub(dirty, sep + 1)); " +
                    "local flushed = tonumber(ARGV[2]); " +
                    "if not curNew or curNew <= flushed then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "  return 1; " +
                    "end; " +
                    "redis.call('HSET', KEYS[1], ARGV[1], string.format('%.0f:%.0f', flushed, curNew)); " +
                    "return 0", Long.class);

    /**
     * 群聊已读游标原子推进 + 异步落库登记 + 群回执区间合并。
     * KEYS[1]: im:readed:group:position:{groupId}
     * KEYS[2]: im:readed:group:dirty
     * KEYS[3]: im:readed:group:receipt:pending
     * ARGV[1]: userId
     * ARGV[2]: newId
     * ARGV[3]: groupId
     * 返回: {advanced(0/1), oldId, newId}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ADVANCE_GROUP = new DefaultRedisScript<>(
            "local oldVal = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "local oldId = oldVal and tonumber(oldVal) or 0; " +
                    "local newId = tonumber(ARGV[2]); " +
                    "if newId <= oldId then return {0, oldId, oldId} end; " +
                    "redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]); " +
                    "redis.call('SADD', KEYS[2], ARGV[3] .. ':' .. ARGV[1]); " +
                    "local pending = redis.call('HGET', KEYS[3], ARGV[3]); " +
                    "local minOld = oldId; " +
                    "local maxNew = newId; " +
                    "if pending then " +
                    "  local sep = string.find(pending, ':'); " +
                    "  if sep then " +
                    "    local prevOld = tonumber(string.sub(pending, 1, sep - 1)); " +
                    "    local prevNew = tonumber(string.sub(pending, sep + 1)); " +
                    "    if prevOld and prevOld < minOld then minOld = prevOld end; " +
                    "    if prevNew and prevNew > maxNew then maxNew = prevNew end; " +
                    "  end; " +
                    "end; " +
                    "redis.call('HSET', KEYS[3], ARGV[3], string.format('%.0f:%.0f', minOld, maxNew)); " +
                    "return {1, oldId, newId}", List.class);

    /**
     * 原子弹出最多 N 个待刷新回执的群及其合并区间，保证多实例部署不重复处理同一批次。
     * KEYS[1]: im:readed:group:receipt:pending
     * ARGV[1]: limit
     * 返回: 扁平列表 [groupId1, range1, groupId2, range2, ...]
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> POP_GROUP_RECEIPT_PENDING = new DefaultRedisScript<>(
            "local keys = redis.call('HKEYS', KEYS[1]); " +
                    "local limit = tonumber(ARGV[1]); " +
                    "local res = {}; " +
                    "local count = math.min(#keys, limit); " +
                    "for i = 1, count do " +
                    "  local k = keys[i]; " +
                    "  local v = redis.call('HGET', KEYS[1], k); " +
                    "  redis.call('HDEL', KEYS[1], k); " +
                    "  table.insert(res, k); " +
                    "  table.insert(res, v); " +
                    "end; " +
                    "return res", List.class);

    /**
     * 缓存缺失回源群游标：仅在 field 不存在或旧值更小时写入，防止回源覆盖并发推进的新游标。
     * KEYS[1]: im:readed:group:position:{groupId}
     * ARGV: [userId1, maxId1, userId2, maxId2, ...]
     */
    private static final DefaultRedisScript<Long> BACKFILL_GROUP = new DefaultRedisScript<>(
            "local written = 0; " +
                    "for i = 1, #ARGV, 2 do " +
                    "  local cur = redis.call('HGET', KEYS[1], ARGV[i]); " +
                    "  local incoming = tonumber(ARGV[i + 1]); " +
                    "  if (not cur) or (tonumber(cur) < incoming) then " +
                    "    redis.call('HSET', KEYS[1], ARGV[i], ARGV[i + 1]); " +
                    "    written = written + 1; " +
                    "  end; " +
                    "end; " +
                    "return written", Long.class);

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;

    public record AdvanceResult(boolean advanced, long oldId, long newId) {
    }

    public record ReceiptWindow(long groupId, long minOldId, long maxNewId) {
    }

    /**
     * 原子推进私聊已读游标（sendId -> recvId 方向）。
     */
    public AdvanceResult advancePrivatePosition(Long sendId, Long recvId, Long messageId, long fallbackOldId) {
        String key = privateReadKey(sendId, recvId);
        String pair = sendId + ":" + recvId;
        String ttl = Long.toString(TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS));
        List<?> result = redis.execute(
                ADVANCE_PRIVATE,
                List.of(key, RedisKey.IM_PRIVATE_READED_DIRTY),
                messageId.toString(),
                ttl,
                pair,
                Long.toString(Math.max(0L, fallbackOldId))
        );
        return parseAdvanceResult(result, messageId);
    }

    /**
     * 读取私聊已读游标缓存（未命中返回 null）。
     */
    public Long getCachedPrivatePosition(Long sendId, Long recvId) {
        String val = redis.opsForValue().get(privateReadKey(sendId, recvId));
        return StrUtil.isBlank(val) ? null : Long.parseLong(val);
    }

    /**
     * 批量读取多个会话的私聊已读游标（用于离线拉取时修正尚未异步刷库的 status）。
     */
    public Map<String, Long> multiGetPrivatePositions(List<String> sendRecvPairs) {
        if (sendRecvPairs.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> keys = new ArrayList<>(sendRecvPairs.size());
        for (String pair : sendRecvPairs) {
            keys.add(StrUtil.join(":", RedisKey.IM_PRIVATE_READED_POSITION, pair));
        }
        List<String> values = redis.opsForValue().multiGet(keys);
        Map<String, Long> result = new HashMap<>(sendRecvPairs.size());
        if (values == null) {
            return result;
        }
        for (int i = 0; i < sendRecvPairs.size(); i++) {
            String val = values.get(i);
            if (StrUtil.isNotBlank(val)) {
                result.put(sendRecvPairs.get(i), Long.parseLong(val));
            }
        }
        return result;
    }

    /**
     * 缓存缺失时回填私聊已读游标（仅在 key 不存在时写入，不覆盖并发推进的新值）。
     */
    public void cachePrivatePositionIfAbsent(Long sendId, Long recvId, Long messageId) {
        if (messageId == null || messageId <= 0) {
            return;
        }
        redis.opsForValue().setIfAbsent(
                privateReadKey(sendId, recvId),
                messageId.toString(),
                Constant.MAX_OFFLINE_MESSAGE_DAYS,
                TimeUnit.DAYS
        );
    }

    /**
     * 原子推进群聊已读游标，并登记异步落库与群回执合并刷新。
     */
    public AdvanceResult advanceGroupPosition(Long groupId, Long userId, Long messageId) {
        ensureGroupLoaded(groupId);
        String key = groupReadKey(groupId);
        List<?> result = redis.execute(
                ADVANCE_GROUP,
                List.of(key, RedisKey.IM_GROUP_READED_DIRTY, RedisKey.IM_GROUP_RECEIPT_PENDING),
                userId.toString(),
                messageId.toString(),
                groupId.toString()
        );
        return parseAdvanceResult(result, messageId);
    }

    /**
     * 获取某用户在某群的已读最大消息 ID（缓存缺失时自动回源 DB）。
     */
    public long getGroupReadedMaxId(Long groupId, Long userId) {
        ensureGroupLoaded(groupId);
        Object val = redis.opsForHash().get(groupReadKey(groupId), userId.toString());
        return val == null ? -1L : Long.parseLong(val.toString());
    }

    /**
     * 获取群内所有成员的已读位置映射（缓存缺失时自动回源 DB）。
     */
    public Map<Long, Long> getGroupReadPositions(Long groupId) {
        ensureGroupLoaded(groupId);
        Map<Object, Object> entries = redis.opsForHash().entries(groupReadKey(groupId));
        if (entries.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, Long> result = new HashMap<>(entries.size());
        entries.forEach((k, v) -> {
            if (k != null && v != null) {
                result.put(Long.valueOf(k.toString()), Long.valueOf(v.toString()));
            }
        });
        return result;
    }

    /**
     * 弹出待合并推送的群回执窗口列表。
     */
    public List<ReceiptWindow> popPendingGroupReceipts() {
        List<?> raw = redis.execute(
                POP_GROUP_RECEIPT_PENDING,
                List.of(RedisKey.IM_GROUP_RECEIPT_PENDING),
                Integer.toString(GROUP_RECEIPT_POP_BATCH)
        );
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<ReceiptWindow> windows = new ArrayList<>(raw.size() / 2);
        for (int i = 0; i + 1 < raw.size(); i += 2) {
            long groupId = Long.parseLong(raw.get(i).toString());
            String range = raw.get(i + 1).toString();
            int sep = range.indexOf(':');
            if (sep <= 0) {
                continue;
            }
            long minOld = Long.parseLong(range.substring(0, sep));
            long maxNew = Long.parseLong(range.substring(sep + 1));
            if (maxNew > minOld) {
                windows.add(new ReceiptWindow(groupId, minOld, maxNew));
            }
        }
        return windows;
    }

    /**
     * 后台定时将私聊已读脏区间异步刷入 MySQL im_private_message.status，避免阻塞 HTTP 线程和全局批量锁。
     */
    @Scheduled(fixedDelay = 200)
    public void flushPrivateReadPositions() {
        Map<Object, Object> entries = redis.opsForHash().entries(RedisKey.IM_PRIVATE_READED_DIRTY);
        if (entries.isEmpty()) {
            return;
        }
        Long minPendingId = findMinPendingPrivateMessageId();
        int processed = 0;
        for (Map.Entry<Object, Object> entry : entries.entrySet()) {
            if (processed >= PRIVATE_FLUSH_BATCH) {
                break;
            }
            String pair = entry.getKey().toString();
            String range = entry.getValue().toString();
            int pairSep = pair.indexOf(':');
            int rangeSep = range.indexOf(':');
            if (pairSep <= 0 || rangeSep <= 0) {
                redis.opsForHash().delete(RedisKey.IM_PRIVATE_READED_DIRTY, pair);
                continue;
            }
            long sendId = Long.parseLong(pair.substring(0, pairSep));
            long recvId = Long.parseLong(pair.substring(pairSep + 1));
            long oldId = Long.parseLong(range.substring(0, rangeSep));
            long newId = Long.parseLong(range.substring(rangeSep + 1));
            // 若尚有 id <= newId 的私聊消息在待写队列未入库，延后到下一轮再刷，避免 UPDATE 早于 INSERT
            if (minPendingId != null && minPendingId <= newId) {
                continue;
            }
            try {
                jdbc.update(
                        "UPDATE im_private_message SET status=? WHERE send_id=? AND recv_id=? " +
                                "AND id>? AND id<=? AND status<>?",
                        MessageStatus.READED.code(), sendId, recvId, oldId, newId, MessageStatus.RECALL.code()
                );
                redis.execute(
                        ACK_PRIVATE_DIRTY,
                        List.of(RedisKey.IM_PRIVATE_READED_DIRTY),
                        pair,
                        Long.toString(newId)
                );
                processed++;
            } catch (Exception e) {
                log.error("异步刷新私聊已读状态失败，保留脏记录等待重试, pair={}, range={}", pair, range, e);
            }
        }
    }

    /**
     * 后台定时将群聊已读游标异步批量持久化到 im_group_read_position（GREATEST 防乱序回退）。
     */
    @Scheduled(fixedDelay = 500)
    public void flushGroupReadPositions() {
        Set<String> members = redis.opsForSet().distinctRandomMembers(RedisKey.IM_GROUP_READED_DIRTY, GROUP_FLUSH_BATCH);
        if (members == null || members.isEmpty()) {
            return;
        }
        Map<Long, List<Long>> usersByGroup = new LinkedHashMap<>();
        List<String> validMembers = new ArrayList<>(members.size());
        for (String member : members) {
            int sep = member.indexOf(':');
            if (sep <= 0) {
                redis.opsForSet().remove(RedisKey.IM_GROUP_READED_DIRTY, member);
                continue;
            }
            validMembers.add(member);
            long groupId = Long.parseLong(member.substring(0, sep));
            long userId = Long.parseLong(member.substring(sep + 1));
            usersByGroup.computeIfAbsent(groupId, k -> new ArrayList<>()).add(userId);
        }
        if (usersByGroup.isEmpty()) {
            return;
        }
        List<Object[]> rows = new ArrayList<>();
        Timestamp now = new Timestamp(System.currentTimeMillis());
        for (Map.Entry<Long, List<Long>> entry : usersByGroup.entrySet()) {
            Long groupId = entry.getKey();
            List<Long> userIds = entry.getValue();
            List<Object> fields = new ArrayList<>(userIds.size());
            for (Long userId : userIds) {
                fields.add(userId.toString());
            }
            List<Object> values = redis.opsForHash().multiGet(groupReadKey(groupId), fields);
            for (int i = 0; i < userIds.size(); i++) {
                Object val = values.get(i);
                if (val != null) {
                    rows.add(new Object[]{groupId, userIds.get(i), Long.valueOf(val.toString()), now});
                }
            }
        }
        if (rows.isEmpty()) {
            redis.opsForSet().remove(RedisKey.IM_GROUP_READED_DIRTY, validMembers.toArray());
            return;
        }
        try {
            String placeholders = String.join(",", Collections.nCopies(rows.size(), "(?,?,?,?)"));
            String sql = "INSERT INTO im_group_read_position (group_id, user_id, max_readed_id, update_time) VALUES " +
                    placeholders +
                    " ON DUPLICATE KEY UPDATE max_readed_id = GREATEST(max_readed_id, VALUES(max_readed_id)), " +
                    "update_time = VALUES(update_time)";
            List<Object> args = new ArrayList<>(rows.size() * 4);
            for (Object[] row : rows) {
                Collections.addAll(args, row);
            }
            jdbc.update(sql, args.toArray());
            redis.opsForSet().remove(RedisKey.IM_GROUP_READED_DIRTY, validMembers.toArray());
        } catch (Exception e) {
            log.error("异步持久化群聊已读游标失败，保留脏记录等待重试, count={}", rows.size(), e);
        }
    }

    /**
     * 群已读位置缓存缺失时从 im_group_read_position 回源恢复到 Redis Hash（Lua 保证不覆盖并发新值）。
     */
    private void ensureGroupLoaded(Long groupId) {
        String key = groupReadKey(groupId);
        if (Boolean.TRUE.equals(redis.hasKey(key))) {
            return;
        }
        String loadedKey = StrUtil.join(":", RedisKey.IM_GROUP_READED_LOADED, groupId);
        if (Boolean.TRUE.equals(redis.hasKey(loadedKey))) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT user_id, max_readed_id FROM im_group_read_position WHERE group_id = ?",
                    groupId
            );
            if (!rows.isEmpty()) {
                List<String> args = new ArrayList<>(rows.size() * 2);
                for (Map<String, Object> row : rows) {
                    Object uid = row.get("user_id");
                    Object maxId = row.get("max_readed_id");
                    if (uid != null && maxId != null) {
                        args.add(uid.toString());
                        args.add(maxId.toString());
                    }
                }
                if (!args.isEmpty()) {
                    redis.execute(BACKFILL_GROUP, List.of(key), args.toArray());
                }
            }
            redis.opsForValue().set(loadedKey, "1", GROUP_LOADED_TTL_HOURS, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("从数据库回源群聊已读游标失败，降级继续使用 Redis, groupId={}", groupId, e);
        }
    }

    private Long findMinPendingPrivateMessageId() {
        Set<String> first = redis.opsForZSet().range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, 0);
        if (first == null || first.isEmpty()) {
            return null;
        }
        return Long.valueOf(first.iterator().next());
    }

    private AdvanceResult parseAdvanceResult(List<?> result, Long fallbackNewId) {
        if (result == null || result.size() < 3) {
            return new AdvanceResult(false, fallbackNewId, fallbackNewId);
        }
        boolean advanced = ((Number) result.get(0)).longValue() == 1L;
        long oldId = ((Number) result.get(1)).longValue();
        long newId = ((Number) result.get(2)).longValue();
        return new AdvanceResult(advanced, oldId, newId);
    }

    public static String privateReadKey(Long sendId, Long recvId) {
        return StrUtil.join(":", RedisKey.IM_PRIVATE_READED_POSITION, sendId, recvId);
    }

    public static String groupReadKey(Long groupId) {
        return StrUtil.join(":", RedisKey.IM_GROUP_READED_POSITION, groupId);
    }
}
