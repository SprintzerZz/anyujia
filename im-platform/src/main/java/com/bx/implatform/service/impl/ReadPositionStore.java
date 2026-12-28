package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.enums.MessageStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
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
import java.util.UUID;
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
    private static final int PRIVATE_RECEIPT_POP_BATCH = 200;
    private static final long PRIVATE_RECEIPT_LEASE_MS = 5000L;
    private static final long PRIVATE_RECEIPT_RETRY_DELAY_MS = 500L;
    private static final int LEGACY_DIRTY_SCAN_LIMIT = 200;
    private static final long LEGACY_DIRTY_CURSOR_TTL_SECONDS = 300L;
    private static final int LEGACY_DIRTY_RECONCILE_INTERVAL_TICKS = 50;

    /**
     * P2-R03：按完整 HSCAN 页原子回填旧版 IM_PRIVATE_READED_DIRTY 至 IM_PRIVATE_READED_DIRTY_SET，
     * 并在 SADD 成功后保存跨轮次/跨实例可续跑的游标；不截断页内结果、不依赖集合数量相等判断成员一致性。
     * KEYS[1]=DIRTY_HASH, KEYS[2]=DIRTY_SET, KEYS[3]=CURSOR_KEY
     * ARGV[1]=pageCount, ARGV[2]=cursorTtlSeconds
     * 返回：{nextCursor, scannedCount, addedCount}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> BACKFILL_LEGACY_DIRTY_PAGE = new DefaultRedisScript<>(
            "local cursor = redis.call('GET', KEYS[3]) or '0'; " +
                    "local res = redis.call('HSCAN', KEYS[1], cursor, 'COUNT', tonumber(ARGV[1])); " +
                    "local nextCursor = tostring(res[1]); " +
                    "local kv = res[2]; " +
                    "local scanned = 0; " +
                    "local added = 0; " +
                    "for i = 1, #kv, 2 do " +
                    "  scanned = scanned + 1; " +
                    "  added = added + redis.call('SADD', KEYS[2], kv[i]); " +
                    "end; " +
                    "if nextCursor == '0' then " +
                    "  redis.call('DEL', KEYS[3]); " +
                    "else " +
                    "  redis.call('SET', KEYS[3], nextCursor, 'EX', tonumber(ARGV[2])); " +
                    "end; " +
                    "return {nextCursor, scanned, added}", List.class);

    private int legacyReconcileTicks = 0;
    private static final int GROUP_FLUSH_BATCH = 500;
    private static final int GROUP_RECEIPT_POP_BATCH = 100;
    private static final long GROUP_LOADED_TTL_HOURS = 24;

    /**
     * 私聊已读游标原子推进 + 脏区间合并 + 脏方向 Set 登记。
     * KEYS[1]: im:readed:private:position:{sendId}:{recvId}
     * KEYS[2]: im:readed:private:dirty
     * KEYS[3]: im:readed:private:dirty:set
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
                    "if KEYS[3] and KEYS[3] ~= '' then redis.call('SADD', KEYS[3], ARGV[3]); end; " +
                    "return {1, oldId, newId}", List.class);

    /**
     * 私聊脏区间条件清理：若当前脏区间的目标 newId <= flushedNewId 则同时从 Hash 和 Set 删除，
     * 否则将下界推进到 flushedNewId，避免覆盖并发写入的更大游标或丢失毒消息阻断后的剩余区间。
     * KEYS[1]: im:readed:private:dirty
     * KEYS[2]: im:readed:private:dirty:set
     * ARGV[1]: pairField
     * ARGV[2]: flushedNewId
     */
    private static final DefaultRedisScript<Long> ACK_PRIVATE_DIRTY = new DefaultRedisScript<>(
            "local dirty = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "if not dirty then " +
                    "  if KEYS[2] and KEYS[2] ~= '' then redis.call('SREM', KEYS[2], ARGV[1]); end; " +
                    "  return 0; " +
                    "end; " +
                    "local sep = string.find(dirty, ':'); " +
                    "if not sep then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "  if KEYS[2] and KEYS[2] ~= '' then redis.call('SREM', KEYS[2], ARGV[1]); end; " +
                    "  return 1; " +
                    "end; " +
                    "local curNew = tonumber(string.sub(dirty, sep + 1)); " +
                    "local flushed = tonumber(ARGV[2]); " +
                    "if not curNew or curNew <= flushed then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "  if KEYS[2] and KEYS[2] ~= '' then redis.call('SREM', KEYS[2], ARGV[1]); end; " +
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
     * P2-01 & P2-02 私聊已读回执短窗口合并登记：按 readerId:friendId 仅保留窗口内最大已读消息 ID，
     * 并写入有界调度集合 ZSet（废弃全量 HKEYS 扫描）。
     * KEYS[1]: im:readed:private:receipt:pending (Hash)
     * KEYS[2]: im:readed:private:receipt:queue (ZSet, score=dueAtMs)
     * ARGV[1]: pairField ("readerId:friendId"), ARGV[2]: maxReadedId, ARGV[3]: nowMs
     */
    private static final DefaultRedisScript<Long> ENQUEUE_PRIVATE_RECEIPT = new DefaultRedisScript<>(
            "local cur = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "local incoming = tonumber(ARGV[2]); " +
                    "if (not cur) or (tonumber(cur) < incoming) then " +
                    "  redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]); " +
                    "  if not redis.call('ZSCORE', KEYS[2], ARGV[1]) then " +
                    "    redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1]); " +
                    "  end; " +
                    "  return 1; " +
                    "end; " +
                    "return 0", Long.class);

    /**
     * P2-01 & P2-02 有界领取待推送私聊已读回执并保留待确认租约（发送成功后再 ACK，崩溃或失败可按最新最大水位恢复）：
     * KEYS[1]=PENDING_HASH, KEYS[2]=QUEUE_ZSET, KEYS[3]=INFLIGHT_HASH
     * ARGV[1]=nowMs, ARGV[2]=limit, ARGV[3]=leaseUntilMs, ARGV[4]=claimToken
     * 返回扁平列表：[pair1, maxId1, ...]
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_PRIVATE_RECEIPT_PENDING = new DefaultRedisScript<>(
            "local due = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2])); " +
                    "local now = tonumber(ARGV[1]); " +
                    "local res = {}; " +
                    "for i = 1, #due do " +
                    "  local k = due[i]; " +
                    "  local v = redis.call('HGET', KEYS[1], k); " +
                    "  if not v then " +
                    "    redis.call('ZREM', KEYS[2], k); " +
                    "    redis.call('HDEL', KEYS[3], k); " +
                    "  else " +
                    "    local cur = redis.call('HGET', KEYS[3], k); " +
                    "    local canClaim = true; " +
                    "    if cur then " +
                    "      local p1 = string.find(cur, '|'); " +
                    "      local p2 = p1 and string.find(cur, '|', p1 + 1); " +
                    "      local leaseUntil = p2 and tonumber(string.sub(cur, p1 + 1, p2 - 1)); " +
                    "      if leaseUntil and leaseUntil > now then " +
                    "        canClaim = false; " +
                    "        redis.call('ZADD', KEYS[2], leaseUntil, k); " +
                    "      end; " +
                    "    end; " +
                    "    if canClaim then " +
                    "      redis.call('HSET', KEYS[3], k, v .. '|' .. ARGV[3] .. '|' .. ARGV[4]); " +
                    "      redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), k); " +
                    "      table.insert(res, k); " +
                    "      table.insert(res, v); " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "return res", List.class);

    /**
     * P2-02 单方向回执发送成功确认：仅当无更高水位并发写入时删除待推记录；若有更高水位则立即重新入队补发。
     * KEYS[1]=PENDING_HASH, KEYS[2]=QUEUE_ZSET, KEYS[3]=INFLIGHT_HASH
     * ARGV[1]=pairField, ARGV[2]=ackedMaxId, ARGV[3]=claimToken, ARGV[4]=nowMs
     */
    private static final DefaultRedisScript<Long> ACK_PRIVATE_RECEIPT = new DefaultRedisScript<>(
            "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "local p2 = p1 and string.find(cur, '|', p1 + 1); " +
                    "local token = p2 and string.sub(cur, p2 + 1) or ''; " +
                    "if token ~= ARGV[3] then return 0 end; " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "local latest = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "if (not latest) or (tonumber(latest) <= tonumber(ARGV[2])) then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "  redis.call('ZREM', KEYS[2], ARGV[1]); " +
                    "  return 1; " +
                    "end; " +
                    "redis.call('ZADD', KEYS[2], tonumber(ARGV[4]), ARGV[1]); " +
                    "return 2", Long.class);

    /**
     * P2-02 单方向回执发送失败释放租约并按最大水位重排（保留 PENDING_HASH 中的最新最大水位）。
     * KEYS[1]=PENDING_HASH, KEYS[2]=QUEUE_ZSET, KEYS[3]=INFLIGHT_HASH
     * ARGV[1]=pairField, ARGV[2]=claimToken, ARGV[3]=retryAtMs
     */
    private static final DefaultRedisScript<Long> NACK_PRIVATE_RECEIPT = new DefaultRedisScript<>(
            "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "local p2 = p1 and string.find(cur, '|', p1 + 1); " +
                    "local token = p2 and string.sub(cur, p2 + 1) or ''; " +
                    "if token ~= ARGV[2] then return 0 end; " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 1 then " +
                    "  redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1]); " +
                    "end; " +
                    "return 1", Long.class);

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

    @Autowired(required = false)
    private RedissonClient redisson;

    void setRedisson(RedissonClient redisson) {
        this.redisson = redisson;
    }

    public long getPrivateDirtySize() {
        Long size = redis.opsForHash().size(RedisKey.IM_PRIVATE_READED_DIRTY);
        return size == null ? 0L : size;
    }

    public record AdvanceResult(boolean advanced, long oldId, long newId) {
    }

    public record ReceiptWindow(long groupId, long minOldId, long maxNewId) {
    }

    public record PrivateReceiptWindow(long readerId, long friendId, long maxReadedId, String claimToken) {
        public PrivateReceiptWindow(long readerId, long friendId, long maxReadedId) {
            this(readerId, friendId, maxReadedId, "");
        }
    }

    /** P4-09 & P2-01 登记私聊已读回执合并窗口，按方向保留最大水位并入有界调度队列。 */
    public void enqueuePrivateReceipt(Long readerId, Long friendId, Long maxReadedId) {
        if (readerId == null || friendId == null || maxReadedId == null || maxReadedId <= 0) {
            return;
        }
        redis.execute(
                ENQUEUE_PRIVATE_RECEIPT,
                List.of(RedisKey.IM_PRIVATE_RECEIPT_PENDING, RedisKey.IM_PRIVATE_RECEIPT_QUEUE),
                readerId + ":" + friendId,
                maxReadedId.toString(),
                Long.toString(System.currentTimeMillis())
        );
    }

    /** P2-01 & P2-02 有界领取待推送私聊已读回执窗口（保留待确认租约，发送成功后再调用 ackPrivateReceipt）。 */
    public List<PrivateReceiptWindow> claimPendingPrivateReceipts() {
        return claimPendingPrivateReceipts(System.currentTimeMillis());
    }

    public List<PrivateReceiptWindow> claimPendingPrivateReceipts(long nowMs) {
        String claimToken = UUID.randomUUID().toString().replace("-", "");
        long leaseUntilMs = nowMs + PRIVATE_RECEIPT_LEASE_MS;
        List<?> raw = redis.execute(
                CLAIM_PRIVATE_RECEIPT_PENDING,
                List.of(RedisKey.IM_PRIVATE_RECEIPT_PENDING,
                        RedisKey.IM_PRIVATE_RECEIPT_QUEUE,
                        RedisKey.IM_PRIVATE_RECEIPT_INFLIGHT),
                Long.toString(nowMs),
                Integer.toString(PRIVATE_RECEIPT_POP_BATCH),
                Long.toString(leaseUntilMs),
                claimToken
        );
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<PrivateReceiptWindow> windows = new ArrayList<>(raw.size() / 2);
        for (int i = 0; i + 1 < raw.size(); i += 2) {
            String pair = raw.get(i).toString();
            int sep = pair.indexOf(':');
            if (sep <= 0) {
                continue;
            }
            long readerId = Long.parseLong(pair.substring(0, sep));
            long friendId = Long.parseLong(pair.substring(sep + 1));
            long maxId = Long.parseLong(raw.get(i + 1).toString());
            if (maxId > 0) {
                windows.add(new PrivateReceiptWindow(readerId, friendId, maxId, claimToken));
            }
        }
        return windows;
    }

    /** 兼容旧调用名，内部委托至有界租约领取逻辑。 */
    public List<PrivateReceiptWindow> popPendingPrivateReceipts() {
        return claimPendingPrivateReceipts();
    }

    /** P2-02 单方向回执投递成功后确认清理；若期间出现更高水位则保留并立即重入队。 */
    public boolean ackPrivateReceipt(PrivateReceiptWindow window) {
        if (window == null || StrUtil.isBlank(window.claimToken())) {
            return false;
        }
        Long res = redis.execute(
                ACK_PRIVATE_RECEIPT,
                List.of(RedisKey.IM_PRIVATE_RECEIPT_PENDING,
                        RedisKey.IM_PRIVATE_RECEIPT_QUEUE,
                        RedisKey.IM_PRIVATE_RECEIPT_INFLIGHT),
                window.readerId() + ":" + window.friendId(),
                Long.toString(window.maxReadedId()),
                window.claimToken(),
                Long.toString(System.currentTimeMillis())
        );
        return res != null && res > 0;
    }

    /** P2-02 单方向回执投递失败释放租约并按最新最大水位重排重试。 */
    public boolean nackPrivateReceipt(PrivateReceiptWindow window) {
        return nackPrivateReceipt(window, System.currentTimeMillis() + PRIVATE_RECEIPT_RETRY_DELAY_MS);
    }

    public boolean nackPrivateReceipt(PrivateReceiptWindow window, long retryAtMs) {
        if (window == null || StrUtil.isBlank(window.claimToken())) {
            return false;
        }
        Long res = redis.execute(
                NACK_PRIVATE_RECEIPT,
                List.of(RedisKey.IM_PRIVATE_RECEIPT_PENDING,
                        RedisKey.IM_PRIVATE_RECEIPT_QUEUE,
                        RedisKey.IM_PRIVATE_RECEIPT_INFLIGHT),
                window.readerId() + ":" + window.friendId(),
                window.claimToken(),
                Long.toString(retryAtMs)
        );
        return res != null && res > 0;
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
                List.of(key, RedisKey.IM_PRIVATE_READED_DIRTY, RedisKey.IM_PRIVATE_READED_DIRTY_SET),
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
     * P4-03 后台定时将私聊已读脏区间异步刷入 MySQL im_private_message.status：
     * <ul>
     *     <li>废弃全量 HGETALL，改为从 IM_PRIVATE_READED_DIRTY_SET 分批抽样 + HMGET；</li>
     *     <li>加多实例分布式锁 IM_LOCK_PRIVATE_READED_FLUSH，避免多节点并发重复 UPDATE 同一区间；</li>
     *     <li>解除全局 minPendingId 级联阻塞，改按会话方向 (sendId:recvId) 独立计算安全边界：
     *         {@code safeBound = min(newId, dirMinPendingId - 1, dirMinDlqId - 1)}，
     *         确保单条毒消息仅阻塞所属会话方向，其他会话零阻塞，且毒消息修复重放后剩余区间自动推进。</li>
     * </ul>
     */
    @Scheduled(fixedDelay = 200)
    public void flushPrivateReadPositions() {
        RLock lock = redisson != null ? redisson.getLock(RedisKey.IM_LOCK_PRIVATE_READED_FLUSH) : null;
        if (lock != null && !lock.tryLock()) {
            return;
        }
        try {
            // P2-03 滚动升级兼容：若旧版本写入的 IM_PRIVATE_READED_DIRTY Hash 中存在未登记到 DIRTY_SET 的存量条目，有界 HSCAN 回填
            backfillLegacyPrivateDirtySetIfNeeded();
            Set<String> pairs = redis.opsForSet().distinctRandomMembers(
                    RedisKey.IM_PRIVATE_READED_DIRTY_SET, PRIVATE_FLUSH_BATCH);
            if (pairs == null || pairs.isEmpty()) {
                return;
            }
            List<Object> fields = new ArrayList<>(pairs);
            List<Object> ranges = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_READED_DIRTY, fields);
            if (ranges == null) {
                return;
            }
            for (int i = 0; i < fields.size(); i++) {
                String pair = fields.get(i).toString();
                Object rangeObj = i < ranges.size() ? ranges.get(i) : null;
                if (rangeObj == null) {
                    redis.opsForSet().remove(RedisKey.IM_PRIVATE_READED_DIRTY_SET, pair);
                    continue;
                }
                String range = rangeObj.toString();
                int pairSep = pair.indexOf(':');
                int rangeSep = range.indexOf(':');
                if (pairSep <= 0 || rangeSep <= 0) {
                    redis.opsForHash().delete(RedisKey.IM_PRIVATE_READED_DIRTY, pair);
                    redis.opsForSet().remove(RedisKey.IM_PRIVATE_READED_DIRTY_SET, pair);
                    continue;
                }
                long sendId = Long.parseLong(pair.substring(0, pairSep));
                long recvId = Long.parseLong(pair.substring(pairSep + 1));
                long oldId = Long.parseLong(range.substring(0, rangeSep));
                long newId = Long.parseLong(range.substring(rangeSep + 1));

                long safeBound = computeSafeReadBound(sendId, recvId, newId);
                if (safeBound <= oldId) {
                    // 该方向尚有 id <= oldId+1 的未落库消息或未修复毒消息，仅延后当前方向，不影响其他会话
                    continue;
                }
                try {
                    jdbc.update(
                            "UPDATE im_private_message SET status=? WHERE send_id=? AND recv_id=? " +
                                    "AND id>? AND id<=? AND status<>?",
                            MessageStatus.READED.code(), sendId, recvId, oldId, safeBound, MessageStatus.RECALL.code()
                    );
                    redis.execute(
                            ACK_PRIVATE_DIRTY,
                            List.of(RedisKey.IM_PRIVATE_READED_DIRTY, RedisKey.IM_PRIVATE_READED_DIRTY_SET),
                            pair,
                            Long.toString(safeBound)
                    );
                } catch (Exception e) {
                    log.error("异步刷新私聊已读状态失败，保留脏记录等待重试, pair={}, range={}, safeBound={}",
                            pair, range, safeBound, e);
                }
            }
        } finally {
            if (lock != null) {
                lock.unlock();
            }
        }
    }

    /**
     * P2-03 & P2-R03：滚动升级兼容旧版 IM_PRIVATE_READED_DIRTY Hash 的存量脏记录：
     * <ul>
     *     <li>按完整 HSCAN 页原子执行回填并持久化游标（在 IM_LOCK_PRIVATE_READED_FLUSH 保护下多实例无缝交接），
     *         绝不截断页内结果或每次从头扫描导致后页饥饿；</li>
     *     <li>不以 setSize >= hashSize 误判成员一致：有进行中游标、数量不等或周期性全轮核对时持续推进，直到游标归 0。</li>
     * </ul>
     *
     * @return 本页扫描到的旧 Hash 条目数（0 表示本轮无需扫描）
     */
    int backfillLegacyPrivateDirtySetIfNeeded() {
        Long hashSize = redis.opsForHash().size(RedisKey.IM_PRIVATE_READED_DIRTY);
        if (hashSize == null || hashSize <= 0) {
            return 0;
        }
        String savedCursor = redis.opsForValue().get(RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR);
        boolean inProgress = StrUtil.isNotBlank(savedCursor) && !"0".equals(savedCursor);
        Long setSize = redis.opsForSet().size(RedisKey.IM_PRIVATE_READED_DIRTY_SET);
        boolean sizeMismatch = setSize == null || setSize < hashSize;
        boolean periodicReconcile = (++legacyReconcileTicks >= LEGACY_DIRTY_RECONCILE_INTERVAL_TICKS);
        if (!inProgress && !sizeMismatch && !periodicReconcile) {
            return 0;
        }
        if (periodicReconcile) {
            legacyReconcileTicks = 0;
        }
        try {
            List<?> res = redis.execute(
                    BACKFILL_LEGACY_DIRTY_PAGE,
                    List.of(RedisKey.IM_PRIVATE_READED_DIRTY,
                            RedisKey.IM_PRIVATE_READED_DIRTY_SET,
                            RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR),
                    Integer.toString(LEGACY_DIRTY_SCAN_LIMIT),
                    Long.toString(LEGACY_DIRTY_CURSOR_TTL_SECONDS)
            );
            if (res != null && res.size() >= 2 && res.get(1) instanceof Number n) {
                return n.intValue();
            }
        } catch (Exception e) {
            log.warn("按页扫描旧版私聊已读脏 Hash 补入 Dirty Set 异常", e);
        }
        return 0;
    }

    /**
     * 计算指定会话方向 (sendId -> recvId) 当前允许安全推进 MySQL 已读状态的最大消息 ID：
     * 绝不跨越该方向尚未落库的消息或仍在 DLQ 中未修复的毒消息；
     * 若发现方向索引残留旧 ID（既不在全局 Pending 也不在 DLQ），先核对 MySQL 确认已落库后自动收敛；
     * 达到单轮清理次数上限后仍必须以当前仍存在的最小 Pending ID 截断安全边界（P1-R02）。
     */
    long computeSafeReadBound(long sendId, long recvId, long targetNewId) {
        Long first = PrivateMessageBatchStore.verifiedDirectionMin(redis, sendId, recvId);
        if (first != null) {
            return first == 0 ? targetNewId : Math.min(targetNewId, first - 1);
        }
        long safeBound = targetNewId;
        String pendingDir = PrivateMessageBatchStore.pendingDirKey(sendId, recvId);
        Long dirMinPending = findMinZSetId(pendingDir);
        int reconcileGuard = 0;
        while (dirMinPending != null && dirMinPending <= safeBound && reconcileGuard++ < 8) {
            if (!reconcileOrphanedPendingDirId(pendingDir, dirMinPending)) {
                safeBound = Math.min(safeBound, dirMinPending - 1);
                break;
            }
            dirMinPending = findMinZSetId(pendingDir);
        }
        // P1-R02：退出循环后（含达到清理次数上限 8），仍必须用剩余最小 Pending ID 保守截断安全上界
        if (dirMinPending != null && dirMinPending <= safeBound) {
            safeBound = Math.min(safeBound, dirMinPending - 1);
        }
        Long dirMinDlq = findMinZSetId(PrivateMessageBatchStore.dlqDirKey(sendId, recvId));
        if (dirMinDlq != null && dirMinDlq <= safeBound) {
            safeBound = Math.min(safeBound, dirMinDlq - 1);
        }
        // P2-R04 & P4-FIX4-04(P2-01 & P2-02)：按方向核查未补齐/未验证的 Pending 缺口；
        // 可定位到其他方向的缺口不阻塞本方向，未知归属缺口保守拦截
        Long legacyUnindexedMinId = findLegacyUnindexedMinPendingId(sendId, recvId, safeBound);
        if (legacyUnindexedMinId != null && legacyUnindexedMinId <= safeBound) {
            safeBound = Math.min(safeBound, legacyUnindexedMinId - 1);
        }
        return safeBound;
    }

    private Long findLegacyUnindexedMinPendingId(long sendId, long recvId, long targetUpperBound) {
        return PrivateMessageBatchStore.findUnindexedLegacyPendingMinIdForDirection(
                redis, sendId, recvId, targetUpperBound);
    }

    /**
     * P1-06：核查方向索引中的阻塞 ID 是否为崩溃/升级残留：
     * 仅当该 ID 既不在全局 Pending Hash 也不在 DLQ Hash，且 MySQL 确认已落库时，才清理残留索引并解除阻塞。
     */
    boolean reconcileOrphanedPendingDirId(String pendingDirKey, Long msgId) {
        if (msgId == null) {
            return false;
        }
        String idStr = msgId.toString();
        Boolean inPending = redis.opsForHash().hasKey(RedisKey.IM_PRIVATE_MESSAGE_PENDING, idStr);
        if (Boolean.TRUE.equals(inPending)) {
            return false;
        }
        Boolean inDlq = redis.opsForHash().hasKey(RedisKey.IM_PRIVATE_MESSAGE_DLQ, idStr);
        if (Boolean.TRUE.equals(inDlq)) {
            return false;
        }
        try {
            Integer persisted = jdbc.queryForObject(
                    "SELECT COUNT(1) FROM im_private_message WHERE id = ?", Integer.class, msgId);
            if (persisted != null && persisted > 0) {
                redis.opsForZSet().remove(pendingDirKey, idStr);
                redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, idStr);
                if (redis.opsForValue() != null) {
                    redis.opsForValue().increment(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION);
                }
                PrivateMessageBatchStore.markVerifyDirtyIfInRange(redis, msgId);
                log.warn("清理方向待落库索引中已确认落库的残留 ID: key={}, msgId={}", pendingDirKey, msgId);
                return true;
            }
        } catch (Exception e) {
            log.warn("核查残留方向索引 ID 落库状态失败，保守维持阻塞: key={}, msgId={}", pendingDirKey, msgId, e);
        }
        return false;
    }

    private Long findMinZSetId(String zsetKey) {
        Set<String> minIds = redis.opsForZSet().range(zsetKey, 0, 0);
        if (minIds == null || minIds.isEmpty()) {
            return null;
        }
        String raw = minIds.iterator().next();
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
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
