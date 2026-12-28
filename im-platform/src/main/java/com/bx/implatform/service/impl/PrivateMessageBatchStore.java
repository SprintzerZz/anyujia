package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.bx.implatform.bench.BenchRuntimeConfig;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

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
    private static final long CODE_DUPLICATE = -3;
    private static final long CODE_LOCK_LOST = -4;
    private static final int LEGACY_LOOKUP_PAGE_SIZE = 200;
    private static final int LEGACY_LOOKUP_MAX_PAGES = 50;
    private static final long PENDING_INDEX_HEALTH_TTL_SECONDS = 30L;
    private static final long INLINE_INTEGRITY_CHECK_MAX_PENDING = 2000L;
    private static final int BACKGROUND_HEALTH_CHECK_PAGE_SIZE = 500;
    private static final int DEFAULT_INLINE_VERIFY_MAX_PAGES = 8;
    private static final long HEALTH_CHECK_LOCK_TTL_MS = 15_000L;

    /** P4-FIX4-04(P2-02)：旧写入端未覆盖期间可关闭不可信快照（默认 true，滚动升级期置 false 禁用缓存健康快照） */
    private static volatile boolean globalPendingIndexHealthSnapshotTrusted = true;
    /** P4-FIX5-04(P2-02)：单次读路径分段核查最大页数（默认 8 页 × 500 = 4000 条），超出预算仅推进至连续核实边界 */
    private static volatile int inlineVerifyMaxPages = DEFAULT_INLINE_VERIFY_MAX_PAGES;
    /** P4-FIX5-04(P2-02)：记录范围核查 Lua 调用次数，便于验证按页批量核查而非逐成员往返 */
    private static final AtomicLong verifyRangeLuaCallCounter = new AtomicLong();

    public static boolean isGlobalPendingIndexHealthSnapshotTrusted() {
        return globalPendingIndexHealthSnapshotTrusted;
    }

    public static void setGlobalPendingIndexHealthSnapshotTrusted(boolean trusted) {
        globalPendingIndexHealthSnapshotTrusted = trusted;
    }

    static void setInlineVerifyMaxPages(int maxPages) {
        inlineVerifyMaxPages = Math.max(1, maxPages);
    }

    static long getAndResetVerifyRangeLuaCallCount() {
        return verifyRangeLuaCallCounter.getAndSet(0L);
    }

    @Value("${im.private.pending-index-health-snapshot-enabled:true}")
    public void setPendingIndexHealthSnapshotEnabled(boolean enabled) {
        globalPendingIndexHealthSnapshotTrusted = enabled;
    }

    public enum LookupStatus {
        FOUND,
        NOT_FOUND,
        INDETERMINATE
    }

    public record ExistingMessageLookupResult(LookupStatus status,
                                              PrivateMessage message,
                                              boolean fromUnpublishedStaging,
                                              String errorReason) {
        public static ExistingMessageLookupResult found(PrivateMessage message, boolean fromUnpublishedStaging) {
            return new ExistingMessageLookupResult(LookupStatus.FOUND, message, fromUnpublishedStaging, null);
        }

        public static ExistingMessageLookupResult notFound() {
            return new ExistingMessageLookupResult(LookupStatus.NOT_FOUND, null, false, null);
        }

        public static ExistingMessageLookupResult indeterminate(String reason) {
            return new ExistingMessageLookupResult(LookupStatus.INDETERMINATE, null, false, reason);
        }
    }

    public record PendingIndexHealth(boolean healthy, Long minUnindexedId, Long unknownMinUnindexedId,
                                     int missingMetaCount, int missingDirCount,
                                     int staleMetaCount, int anomalyCount,
                                     Map<String, Long> dirGaps, String version, boolean published) {
        public Long minGapForDirection(Long sendId, Long recvId) {
            Long min = unknownMinUnindexedId;
            if (sendId != null && recvId != null) {
                if (dirGaps != null) {
                    Long dg = dirGaps.get(sendId + ":" + recvId);
                    if (dg != null && (min == null || dg < min)) {
                        min = dg;
                    }
                }
                return min;
            }
            return minUnindexedId;
        }
    }

    public record BoundedHealthCheckResult(boolean lockAcquired, int backfilled, int verifiedInStep,
                                           boolean roundCompleted, boolean snapshotPublished) {
    }

    public static String localIdIndexField(String convKey, Long sendId, String localId) {
        if (StrUtil.isBlank(convKey) || sendId == null || StrUtil.isBlank(localId)) {
            return "";
        }
        return convKey + ":" + sendId + ":" + localId;
    }

    // 与方向 ZSET 同一 Lua 更新。用户索引用于离线拉取，独立计数用于发现方向索引丢失。
    private static final String SCOPE_COUNTS = RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":counts";
    private static final String USER_PENDING = RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":user:";
    private static final String LUA_SCOPE = """
            local function changeScope(dir, id, delta)
              local sender, receiver = string.match(dir or '', ':(%%d+):(%%d+)$')
              if not sender then return end
              local users = '%s'
              local counts = '%s'
              local function count(field)
                local n = redis.call('HINCRBY', counts, field, delta)
                if n <= 0 then redis.call('HDEL', counts, field) end
              end
              local function update(user)
                count(users .. user)
                if delta > 0 then
                  redis.call('ZADD', users .. user, id, id)
                else
                  redis.call('ZREM', users .. user, id)
                end
              end
              update(sender)
              if sender ~= receiver then update(receiver) end
              count(dir)
              count('total')
            end
            """.formatted(USER_PENDING, SCOPE_COUNTS);

    /** P4-FIX5-03(P2-01)：若存在进行中的高水位核查轮次且受影响 ID <= watermarkMaxId，则原子登记待复核脏集合与变更序号 */
    private static final String LUA_MARK_VERIFY_DIRTY =
            "local function markVerifyDirtyIfInRange(stateKey, dirtyKey, dirtySeqKey, idNum, idStr) " +
                    "  if not stateKey or stateKey == '' or not idNum then return end; " +
                    "  local wmRaw = redis.call('HGET', stateKey, 'watermarkMaxId'); " +
                    "  if wmRaw then " +
                    "    local wm = tonumber(wmRaw); " +
                    "    if wm and idNum <= wm then " +
                    "      redis.call('ZADD', dirtyKey, idNum, idStr); " +
                    "      redis.call('INCR', dirtySeqKey); " +
                    "    end; " +
                    "  end; " +
                    "end; ";

    /**
     * KEYS: id 计数器、待写 hash、待写 id zset、会话序号、会话最大 id、会话方向待写 zset、消息方向元数据 hash、localId 身份索引 hash、索引版本号、核查状态、核查脏集合、核查脏序号；
     * ARGV: 去掉结尾 } 的消息 JSON、最大 id 过期秒数、方向元数据前缀(sendId:recvId:convKey)、localId 身份索引键。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ENQUEUE = new DefaultRedisScript<>(
            LUA_MARK_VERIFY_DIRTY + LUA_SCOPE +
                    "if redis.call('EXISTS', KEYS[1]) == 0 then return {0, 0} end; " +
                    "if redis.call('EXISTS', KEYS[4]) == 0 then return {-2, 0} end; " +
                    "if tonumber(redis.call('GET', KEYS[1])) >= 9007199254740991 then return {-1, 0} end; " +
                    "local id=redis.call('INCR', KEYS[1]); local seq=redis.call('INCR', KEYS[4]); " +
                    "local member=string.format('%.0f', id); " +
                    "local seqStr=string.format('%.0f', seq); " +
                    "redis.call('HSET', KEYS[2], member, ARGV[1] .. '\"seqNo\":' .. seqStr .. '}'); " +
                    "redis.call('ZADD', KEYS[3], id, member); " +
                    "redis.call('SET', KEYS[5], member, 'EX', ARGV[2]); " +
                    "if KEYS[6] and KEYS[6] ~= '' then redis.call('ZADD', KEYS[6], id, member); changeScope(KEYS[6], member, 1); end; " +
                    "if KEYS[7] and KEYS[7] ~= '' and ARGV[3] and ARGV[3] ~= '' then " +
                    "  redis.call('HSET', KEYS[7], member, ARGV[3] .. '|' .. seqStr); " +
                    "end; " +
                    "if KEYS[8] and KEYS[8] ~= '' and ARGV[4] and ARGV[4] ~= '' then " +
                    "  redis.call('HSET', KEYS[8], ARGV[4], member); " +
                    "end; " +
                    "if KEYS[9] and KEYS[9] ~= '' then redis.call('INCR', KEYS[9]); end; " +
                    "markVerifyDirtyIfInRange(KEYS[10], KEYS[11], KEYS[12], id, member); " +
                    "return {id, seq}", List.class);
    /**
     * P4-04 + P4-07 + P4-FIX3-04(P2-02) + P4-FIX4-04(P2-02) + P4-FIX5-03(P2-01) 原子幂等发号 + 暂存 + 身份索引 + 索引版本递增 + 可选回查锁所有权校验 + 独立待投递任务写入：
     * KEYS[1]=id计数器, KEYS[2]=待落库hash, KEYS[3]=待落库zset, KEYS[4]=会话序号, KEYS[5]=会话maxId,
     * KEYS[6]=会话方向待写zset, KEYS[7]=幂等键(可为空), KEYS[8]=待投递载荷hash, KEYS[9]=待投递调度zset,
     * KEYS[10]=待投递租约hash, KEYS[11]=待投递创建时间zset, KEYS[12]=消息方向元数据hash,
     * KEYS[13]=Pending localId身份索引hash, KEYS[14]=幂等回查锁key(可为空), KEYS[15]=索引版本号key,
     * KEYS[16]=核查状态, KEYS[17]=核查脏集合, KEYS[18]=核查脏序号。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ENQUEUE_IDEMPOTENT_WITH_DELIVERY = new DefaultRedisScript<>(
            LUA_MARK_VERIFY_DIRTY + LUA_SCOPE +
                    "if KEYS[14] and KEYS[14] ~= '' and redis.call('GET', KEYS[14]) ~= ARGV[12] then return {-4, 0} end; " +
                    "if KEYS[7] ~= '' and redis.call('EXISTS', KEYS[7]) == 1 then return {-3, 0} end; " +
                    "if KEYS[13] and KEYS[13] ~= '' and ARGV[11] and ARGV[11] ~= '' " +
                    "    and redis.call('HEXISTS', KEYS[13], ARGV[11]) == 1 then return {-3, 0} end; " +
                    "if redis.call('EXISTS', KEYS[1]) == 0 then return {0, 0} end; " +
                    "if redis.call('EXISTS', KEYS[4]) == 0 then return {-2, 0} end; " +
                    "if tonumber(redis.call('GET', KEYS[1])) >= 9007199254740991 then return {-1, 0} end; " +
                    "local id=redis.call('INCR', KEYS[1]); local seq=redis.call('INCR', KEYS[4]); " +
                    "local member=string.format('%.0f', id); " +
                    "local seqStr=string.format('%.0f', seq); " +
                    "redis.call('HSET', KEYS[2], member, ARGV[1] .. '\"seqNo\":' .. seqStr .. '}'); " +
                    "redis.call('ZADD', KEYS[3], id, member); " +
                    "redis.call('SET', KEYS[5], member, 'EX', ARGV[2]); " +
                    "if KEYS[6] ~= '' then redis.call('ZADD', KEYS[6], id, member); changeScope(KEYS[6], member, 1); end; " +
                    "if KEYS[12] and KEYS[12] ~= '' and ARGV[10] and ARGV[10] ~= '' then " +
                    "  redis.call('HSET', KEYS[12], member, ARGV[10] .. '|' .. seqStr); " +
                    "end; " +
                    "if KEYS[13] and KEYS[13] ~= '' and ARGV[11] and ARGV[11] ~= '' then " +
                    "  redis.call('HSET', KEYS[13], ARGV[11], member); " +
                    "end; " +
                    "if KEYS[15] and KEYS[15] ~= '' then redis.call('INCR', KEYS[15]); end; " +
                    "markVerifyDirtyIfInRange(KEYS[16], KEYS[17], KEYS[18], id, member); " +
                    "if KEYS[7] ~= '' then " +
                    "  redis.call('SET', KEYS[7], member .. '|' .. seqStr .. '|' .. ARGV[3] .. '|' .. ARGV[4] .. '|0', 'EX', ARGV[5]); " +
                    "end; " +
                    "if ARGV[6] ~= '' then " +
                    "  redis.call('HSET', KEYS[8], member, ARGV[6] .. '\"messageId\":' .. member .. ',\"seqNo\":' .. seqStr .. '}'); " +
                    "  redis.call('ZADD', KEYS[9], tonumber(ARGV[7]), member); " +
                    "  redis.call('HSET', KEYS[10], member, ARGV[8]); " +
                    "  if KEYS[11] and KEYS[11] ~= '' then redis.call('ZADD', KEYS[11], tonumber(ARGV[9]), member); end; " +
                    "end; " +
                    "return {id, seq}", List.class);

    private static final DefaultRedisScript<Long> MARK_IDEMPOTENT_PUBLISHED = new DefaultRedisScript<>(
            "local v = redis.call('GET', KEYS[1]); if not v then return 0 end; " +
                    "if string.sub(v, -2) == '|0' then " +
                    "redis.call('SET', KEYS[1], string.sub(v, 1, -3) .. '|1', 'KEEPTTL'); return 1 end; return 0",
            Long.class);

    public record IdempotencyRecord(long id, long seqNo, long sendTimeMs, String contentHash, boolean published) {
        public String encode() {
            return id + "|" + seqNo + "|" + sendTimeMs + "|" + (contentHash == null ? "" : contentHash) + "|" + (published ? "1" : "0");
        }

        public static IdempotencyRecord parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String[] parts = raw.split("\\|", -1);
            if (parts.length < 5) {
                return null;
            }
            try {
                return new IdempotencyRecord(
                        Long.parseLong(parts[0]),
                        Long.parseLong(parts[1]),
                        Long.parseLong(parts[2]),
                        parts[3],
                        "1".equals(parts[4]));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    public static String buildIdempotencyKey(String convKey, Long sendId, String localId) {
        return RedisKey.IM_PRIVATE_MESSAGE_IDEMPOTENCY + ":" + convKey + ":" + sendId + ":" + localId;
    }

    public IdempotencyRecord findIdempotencyRecord(String idempKey) {
        if (StrUtil.isBlank(idempKey)) {
            return null;
        }
        return IdempotencyRecord.parse(redis.opsForValue().get(idempKey));
    }

    public void saveIdempotencyRecordIfAbsent(String idempKey, IdempotencyRecord record, long ttlSeconds) {
        if (StrUtil.isBlank(idempKey) || record == null) {
            return;
        }
        redis.opsForValue().setIfAbsent(idempKey, record.encode(), Math.max(60L, ttlSeconds), TimeUnit.SECONDS);
    }

    public void markIdempotentPublished(String idempKey) {
        if (StrUtil.isBlank(idempKey)) {
            return;
        }
        redis.execute(MARK_IDEMPOTENT_PUBLISHED, List.of(idempKey));
    }

    /**
     * P4-04 + P4-07 原子完成：私聊发送幂等判重 + 发号 + 待落库暂存 + 独立待投递任务写入。
     *
     * @return {@code true} 表示本次新建分配成功；{@code false} 表示幂等键已存在（未消耗新 id/seqNo）
     */
    public boolean enqueueNewIdempotentWithDelivery(PrivateMessage message,
                                                    String seqKey,
                                                    String maxIdKey,
                                                    long maxIdTtlSeconds,
                                                    String idempKey,
                                                    String contentHash,
                                                    long idempTtlSeconds,
                                                    PrivateDeliveryCompensationService.PendingPrivateDeliveryTask deliveryTask,
                                                    long initialLeaseUntilMs,
                                                    String initialLeaseValue,
                                                    Runnable seqInitializer) {
        return enqueueNewIdempotentWithDelivery(message, seqKey, maxIdKey, maxIdTtlSeconds,
                idempKey, contentHash, idempTtlSeconds, deliveryTask, initialLeaseUntilMs, initialLeaseValue,
                "", "", seqInitializer);
    }

    /**
     * P4-04 + P4-07 + P4-FIX3-04(P2-02)：支持在 Lua 中原子核实回查锁令牌后发号并登记 Pending 身份索引。
     */
    public boolean enqueueNewIdempotentWithDelivery(PrivateMessage message,
                                                    String seqKey,
                                                    String maxIdKey,
                                                    long maxIdTtlSeconds,
                                                    String idempKey,
                                                    String contentHash,
                                                    long idempTtlSeconds,
                                                    PrivateDeliveryCompensationService.PendingPrivateDeliveryTask deliveryTask,
                                                    long initialLeaseUntilMs,
                                                    String initialLeaseValue,
                                                    String fallbackLockKey,
                                                    String fallbackLockToken,
                                                    Runnable seqInitializer) {
        String dirKey = (message.getSendId() != null && message.getRecvId() != null)
                ? pendingDirKey(message.getSendId(), message.getRecvId()) : "";
        String metaPrefix = buildPendingMetaPrefix(message.getSendId(), message.getRecvId(), message.getConvKey());
        String localIdField = localIdIndexField(message.getConvKey(), message.getSendId(), message.getLocalId());
        List<String> keys = List.of(
                RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                seqKey,
                maxIdKey,
                dirKey,
                idempKey == null ? "" : idempKey,
                RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                fallbackLockKey == null ? "" : fallbackLockKey,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ
        );
        message.setId(null);
        message.setSeqNo(null);
        String msgJson = JSON.toJSONString(message);
        String msgPrefix = msgJson.length() > 2 ? msgJson.substring(0, msgJson.length() - 1) + "," : "{";
        String ttl = Long.toString(maxIdTtlSeconds);
        String sendTimeMs = Long.toString(message.getSendTime() != null
                ? message.getSendTime().getTime() : System.currentTimeMillis());
        String idempTtl = Long.toString(Math.max(60L, idempTtlSeconds));
        String deliveryPrefix = "";
        long deliveryCreatedAtMs = System.currentTimeMillis();
        if (deliveryTask != null) {
            deliveryCreatedAtMs = deliveryTask.getCreatedAtMs() > 0
                    ? deliveryTask.getCreatedAtMs() : deliveryCreatedAtMs;
            deliveryTask.setMessageId(null);
            deliveryTask.setSeqNo(null);
            String delJson = JSON.toJSONString(deliveryTask);
            deliveryPrefix = delJson.length() > 2 ? delJson.substring(0, delJson.length() - 1) + "," : "{";
        }
        String leaseUntilStr = Long.toString(initialLeaseUntilMs);
        String leaseValStr = initialLeaseValue == null ? "" : initialLeaseValue;
        String deliveryCreatedStr = Long.toString(deliveryCreatedAtMs);
        String lockTokenStr = fallbackLockToken == null ? "" : fallbackLockToken;

        for (int attempt = 0; attempt < 4; attempt++) {
            long luaStart = System.nanoTime();
            List<?> result = redis.execute(
                    ENQUEUE_IDEMPOTENT_WITH_DELIVERY,
                    keys,
                    msgPrefix,
                    ttl,
                    sendTimeMs,
                    contentHash == null ? "" : contentHash,
                    idempTtl,
                    deliveryPrefix,
                    leaseUntilStr,
                    leaseValStr,
                    deliveryCreatedStr,
                    metaPrefix,
                    localIdField,
                    lockTokenStr
            );
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateLuaDuration("enqueue", System.nanoTime() - luaStart);
            }
            long code = result == null || result.isEmpty() ? CODE_ID_OVERFLOW : ((Number) result.get(0)).longValue();
            if (code > 0) {
                long seq = ((Number) result.get(1)).longValue();
                message.setId(code);
                message.setSeqNo(seq);
                if (deliveryTask != null) {
                    deliveryTask.setMessageId(code);
                    deliveryTask.setSeqNo(seq);
                    if (deliveryTask.getData() != null) {
                        deliveryTask.getData().setId(code);
                        deliveryTask.getData().setSeqNo(seq);
                    }
                }
                return true;
            }
            if (code == CODE_DUPLICATE) {
                return false;
            }
            if (code == CODE_LOCK_LOST) {
                throw new IllegalStateException("幂等回查锁已过期或所有权丢失，拒绝继续发号");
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

    /**
     * P1-06 & P4-FIX3-04(P2-02) & P4-FIX4-04(P2-02)：原子确认单方向已落库消息：同时移除全局 Pending Hash/ZSet、方向索引、元数据，
     * 按原 ID 条件清理 PENDING_LOCAL_ID，并原子递增索引版本号。
    /**
     * P5-OPT-01：单次 Lua 批量原子确认已落库消息，将按方向循环的 200～500 次网络往返合并为 1 次 RTT，
     * 并在脚本内合并同一用户/方向/总计的 HINCRBY 扣减与单次高水位读取，显著缩短批量锁持有时间与 Redis 命令数。
     * KEYS[1]=PENDING, KEYS[2]=PENDING_IDS, KEYS[3]=PENDING_META, KEYS[4]=PENDING_LOCAL_ID,
     * KEYS[5]=INDEX_VERSION, KEYS[6]=VERIFY_STATE, KEYS[7]=VERIFY_DIRTY, KEYS[8]=VERIFY_DIRTY_SEQ
     * ARGV: 三元组 [id1, localIdField1, dirKey1, id2, localIdField2, dirKey2, ...]
     */
    private static final DefaultRedisScript<Long> ACK_FLUSHED_BATCH_ATOMIC = new DefaultRedisScript<>(
            ("""
                    local cnt = 0;
                    local totalDec = 0;
                    local dirDec = {};
                    local userDec = {};
                    local users = '%s';
                    local counts = '%s';
                    local wm = nil;
                    if KEYS[6] and KEYS[6] ~= '' then
                      local wmRaw = redis.call('HGET', KEYS[6], 'watermarkMaxId');
                      if wmRaw then wm = tonumber(wmRaw); end;
                    end;
                    local dirtyAdded = 0;
                    for i=1,#ARGV,3 do
                      local id = ARGV[i];
                      local locField = ARGV[i + 1] or '';
                      local dirKey = ARGV[i + 2] or '';
                      redis.call('HDEL', KEYS[1], id);
                      if redis.call('ZREM', KEYS[2], id) == 1 then
                        if dirKey ~= '' then
                          local sender, receiver = string.match(dirKey, ':(%%d+):(%%d+)$');
                          if sender then
                            redis.call('ZREM', users .. sender, id);
                            userDec[sender] = (userDec[sender] or 0) + 1;
                            if sender ~= receiver then
                              redis.call('ZREM', users .. receiver, id);
                              userDec[receiver] = (userDec[receiver] or 0) + 1;
                            end;
                            dirDec[dirKey] = (dirDec[dirKey] or 0) + 1;
                            totalDec = totalDec + 1;
                          end;
                        end;
                      end;
                      if KEYS[3] and KEYS[3] ~= '' then redis.call('HDEL', KEYS[3], id); end;
                      if dirKey ~= '' then redis.call('ZREM', dirKey, id); end;
                      if KEYS[4] and KEYS[4] ~= '' and locField ~= '' then
                        if redis.call('HGET', KEYS[4], locField) == id then redis.call('HDEL', KEYS[4], locField); end;
                      end;
                      if wm then
                        local idNum = tonumber(id);
                        if idNum and idNum <= wm then
                          redis.call('ZADD', KEYS[7], idNum, id);
                          dirtyAdded = dirtyAdded + 1;
                        end;
                      end;
                      cnt = cnt + 1;
                    end;
                    if dirtyAdded > 0 then redis.call('INCRBY', KEYS[8], dirtyAdded); end;
                    for u, d in pairs(userDec) do
                      local f = users .. u;
                      local n = redis.call('HINCRBY', counts, f, -d);
                      if n <= 0 then redis.call('HDEL', counts, f); end;
                    end;
                    for dk, d in pairs(dirDec) do
                      local n = redis.call('HINCRBY', counts, dk, -d);
                      if n <= 0 then redis.call('HDEL', counts, dk); end;
                    end;
                    if totalDec > 0 then
                      local n = redis.call('HINCRBY', counts, 'total', -totalDec);
                      if n <= 0 then redis.call('HDEL', counts, 'total'); end;
                    end;
                    if cnt > 0 and KEYS[5] and KEYS[5] ~= '' then redis.call('INCR', KEYS[5]); end;
                    return cnt
                    """).formatted(USER_PENDING, SCOPE_COUNTS), Long.class);

    /**
     * P1-05 & P1-06 & P4-FIX3-04 & P4-FIX4-04 & P4-FIX5-03：原子隔离毒消息至 DLQ，同步维护方向/缺口索引、localId 索引与高水位脏集。
     */
    private static final DefaultRedisScript<Long> ISOLATE_POISON_ATOMIC = new DefaultRedisScript<>(
            LUA_MARK_VERIFY_DIRTY + LUA_SCOPE +
                    "redis.call('HSET', KEYS[4], ARGV[1], ARGV[4]); " +
                    "if KEYS[6] and KEYS[6] ~= '' then redis.call('ZADD', KEYS[6], tonumber(ARGV[2]), ARGV[1]); end; " +
                    "if KEYS[7] and KEYS[7] ~= '' and tonumber(ARGV[3]) > 0 then " +
                    "  redis.call('ZADD', KEYS[7], tonumber(ARGV[3]), ARGV[1]); " +
                    "end; " +
                    "if KEYS[5] and KEYS[5] ~= '' then redis.call('ZREM', KEYS[5], ARGV[1]); end; " +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "if redis.call('ZREM', KEYS[2], ARGV[1]) == 1 then changeScope(KEYS[5], ARGV[1], -1); end; " +
                    "if KEYS[3] and KEYS[3] ~= '' then redis.call('HDEL', KEYS[3], ARGV[1]); end; " +
                    "local locField = ARGV[5] or ''; " +
                    "if locField ~= '' then " +
                    "  if KEYS[8] and KEYS[8] ~= '' and redis.call('HGET', KEYS[8], locField) == ARGV[1] then " +
                    "    redis.call('HDEL', KEYS[8], locField); " +
                    "  end; " +
                    "  if KEYS[9] and KEYS[9] ~= '' then redis.call('HSET', KEYS[9], locField, ARGV[1]); end; " +
                    "end; " +
                    "if KEYS[10] and KEYS[10] ~= '' then redis.call('INCR', KEYS[10]); end; " +
                    "markVerifyDirtyIfInRange(KEYS[11], KEYS[12], KEYS[13], tonumber(ARGV[1]), ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-05 & P1-06 & P4-FIX3-04 & P4-FIX4-04 & P4-FIX5-03：毒消息修复并确认落库 MySQL 后，原子清理 DLQ 主记录、方向/缺口索引、localId 索引并登记脏集。
     */
    private static final DefaultRedisScript<Long> REPLAY_DLQ_CLEANUP_ATOMIC = new DefaultRedisScript<>(
            LUA_MARK_VERIFY_DIRTY +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "if KEYS[2] and KEYS[2] ~= '' then redis.call('ZREM', KEYS[2], ARGV[1]); end; " +
                    "if KEYS[3] and KEYS[3] ~= '' then redis.call('ZREM', KEYS[3], ARGV[1]); end; " +
                    "if KEYS[4] and KEYS[4] ~= '' then redis.call('ZREM', KEYS[4], ARGV[1]); end; " +
                    "if KEYS[5] and KEYS[5] ~= '' then redis.call('HDEL', KEYS[5], ARGV[1]); end; " +
                    "local locField = ARGV[2] or ''; " +
                    "if locField ~= '' then " +
                    "  if KEYS[6] and KEYS[6] ~= '' and redis.call('HGET', KEYS[6], locField) == ARGV[1] then " +
                    "    redis.call('HDEL', KEYS[6], locField); " +
                    "  end; " +
                    "  if KEYS[7] and KEYS[7] ~= '' and redis.call('HGET', KEYS[7], locField) == ARGV[1] then " +
                    "    redis.call('HDEL', KEYS[7], locField); " +
                    "  end; " +
                    "end; " +
                    "if KEYS[8] and KEYS[8] ~= '' then redis.call('INCR', KEYS[8]); end; " +
                    "markVerifyDirtyIfInRange(KEYS[9], KEYS[10], KEYS[11], tonumber(ARGV[1]), ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P4-FIX3-04(P2-04)：按稳定 ID 游标分页读取 ZSet 中严格大于 cursorId 的成员（避免首页长期滞留阻塞后页）。
     * KEYS[1]=ZSET_KEY, ARGV[1]=afterScoreStr('-inf' 或 '(123'), ARGV[2]=limit
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ZRANGE_AFTER_SCORE = new DefaultRedisScript<>(
            "return redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[1], '+inf', 'LIMIT', 0, tonumber(ARGV[2]))",
            List.class);

    /**
     * P4-FIX3-04(P2-04) & P4-FIX4-04(P2-02) & P4-FIX5-03(P2-01)：原子 CAS 写回旧 Pending 索引、递增索引版本号并登记高水位脏集。
     */
    private static final DefaultRedisScript<Long> BACKFILL_PENDING_INDEX_CAS = new DefaultRedisScript<>(
            LUA_MARK_VERIFY_DIRTY +
                    "local curRaw = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "if not curRaw or curRaw ~= ARGV[2] then return 0 end; " +
                    "if redis.call('ZSCORE', KEYS[2], ARGV[1]) == false then return 0 end; " +
                    "redis.call('ZADD', KEYS[4], tonumber(ARGV[4]), ARGV[1]); " +
                    "redis.call('HSET', KEYS[3], ARGV[1], ARGV[3]); " +
                    "if KEYS[5] and KEYS[5] ~= '' and ARGV[5] and ARGV[5] ~= '' then " +
                    "  redis.call('HSET', KEYS[5], ARGV[5], ARGV[1]); " +
                    "end; " +
                    "if KEYS[6] and KEYS[6] ~= '' then redis.call('HDEL', KEYS[6], ARGV[1]); end; " +
                    "if KEYS[7] and KEYS[7] ~= '' then redis.call('INCR', KEYS[7]); end; " +
                    "markVerifyDirtyIfInRange(KEYS[8], KEYS[9], KEYS[10], tonumber(ARGV[1]), ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P4-FIX5-03 & P4-FIX5-04：单次有界 Lua 分页核查权威 PENDING_IDS 区间成员、META、异常与方向索引（每页 1 次 Redis RTT）。
     * KEYS[1]=PENDING_IDS, KEYS[2]=PENDING_META, KEYS[3]=BACKFILL_ANOMALIES
     * ARGV[1]=afterScore, ARGV[2]=maxScore, ARGV[3]=limit, ARGV[4]=pendingDirPrefix,
     * ARGV[5]=targetDirFilter (''=后台全页核查；'__GLOBAL__'=读路径遇任一缺口即早停；'sendId:recvId'=读路径按方向早停且不拦其他方向)
     * 返回：[scanned, lastId, reachedEnd('1'/'0'), unknownMinId, matchingDirGapId, missingMeta, missingDir, anomalies, badId1, kind1, ...]
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> VERIFY_PENDING_RANGE_PAGE = new DefaultRedisScript<>(
            "local repair = KEYS[4] and redis.call('GET', KEYS[4]) == ARGV[6] " +
                    "    and redis.call('HEXISTS', KEYS[5], 'total') == 1; " +
                    "local function restore(key, id) " +
                    "  if redis.call('ZCARD', key) < tonumber(redis.call('HGET', KEYS[5], key) or '0') then " +
                    "    redis.call('ZADD', key, tonumber(id), id); " +
                    "  end; " +
                    "end; " +
                    "local limit = tonumber(ARGV[3]) or 500; " +
                    "local ids = redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[1], ARGV[2], 'LIMIT', 0, limit); " +
                    "local scanned = #ids; " +
                    "local reachedEnd = (scanned < limit) and '1' or '0'; " +
                    "local lastId = scanned > 0 and ids[scanned] or ''; " +
                    "local dirPrefix = ARGV[4] or ''; " +
                    "local targetDir = ARGV[5] or ''; " +
                    "local missingMeta = 0; " +
                    "local missingDir = 0; " +
                    "local anomalies = 0; " +
                    "local unknownMin = ''; " +
                    "local matchingDirGap = ''; " +
                    "local badPairs = {}; " +
                    "for i = 1, scanned do " +
                    "  local idStr = ids[i]; " +
                    "  local isUnknown = false; " +
                    "  if redis.call('HEXISTS', KEYS[3], idStr) == 1 then " +
                    "    anomalies = anomalies + 1; " +
                    "    isUnknown = true; " +
                    "  end; " +
                    "  local meta = redis.call('HGET', KEYS[2], idStr); " +
                    "  if not meta then " +
                    "    missingMeta = missingMeta + 1; " +
                    "    isUnknown = true; " +
                    "  else " +
                    "    local sId, rId = string.match(meta, '^(%d+):(%d+):'); " +
                    "    if not sId or not rId then " +
                    "      missingMeta = missingMeta + 1; " +
                    "      isUnknown = true; " +
                    "    elseif not isUnknown then " +
                    "      local dirField = sId .. ':' .. rId; " +
                    "      local dir = dirPrefix .. ':' .. dirField; " +
                    "      if repair and redis.call('HEXISTS', KEYS[6], idStr) == 1 then " +
                    "        restore(dir, idStr); restore(dirPrefix .. ':user:' .. sId, idStr); " +
                    "        restore(dirPrefix .. ':user:' .. rId, idStr); " +
                    "      end; " +
                    "      if redis.call('ZSCORE', dir, idStr) == false then " +
                    "        missingDir = missingDir + 1; " +
                    "        table.insert(badPairs, idStr); " +
                    "        table.insert(badPairs, 'D:' .. dirField); " +
                    "        if targetDir == '__GLOBAL__' or (targetDir ~= '' and dirField == targetDir) then " +
                    "          if matchingDirGap == '' then matchingDirGap = idStr; end; " +
                    "          reachedEnd = '0'; " +
                    "          break; " +
                    "        end; " +
                    "      end; " +
                    "    end; " +
                    "  end; " +
                    "  if isUnknown then " +
                    "    if unknownMin == '' then unknownMin = idStr; end; " +
                    "    table.insert(badPairs, idStr); " +
                    "    table.insert(badPairs, 'U'); " +
                    "    if targetDir ~= '' then " +
                    "      reachedEnd = '0'; " +
                    "      break; " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "local out = {tostring(scanned), lastId, reachedEnd, unknownMin, matchingDirGap, " +
                    "  tostring(missingMeta), tostring(missingDir), tostring(anomalies)}; " +
                    "for i = 1, #badPairs do table.insert(out, badPairs[i]); end; " +
                    "return out", List.class);

    /**
     * P4-FIX5-03：在锁所有权保护下初始化或加载当前高水位核查轮次（固定本轮最大 ID 与单调 roundEpoch）。
     * KEYS[1]=LOCK_KEY, KEYS[2]=VERIFY_STATE, KEYS[3]=VERIFY_EPOCH, KEYS[4]=PENDING_IDS,
     * KEYS[5]=VERIFY_DIRTY, KEYS[6]=VERIFY_DIR_GAPS_STAGING, KEYS[7]=VERIFY_UNKNOWN_GAPS_STAGING
     * ARGV[1]=lockToken
     * 返回：{'LOCK_LOST'} 或 {'OK', roundEpoch, watermarkMaxId, cursor, mainDone, scannedTotal}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> INIT_OR_LOAD_VERIFY_ROUND = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return {'LOCK_LOST'} end; " +
                    "local epoch = redis.call('HGET', KEYS[2], 'roundEpoch'); " +
                    "if epoch then " +
                    "  return {'OK', epoch, redis.call('HGET', KEYS[2], 'watermarkMaxId') or '0', " +
                    "    redis.call('HGET', KEYS[2], 'cursor') or '', " +
                    "    redis.call('HGET', KEYS[2], 'mainDone') or '0', " +
                    "    redis.call('HGET', KEYS[2], 'scannedTotal') or '0'}; " +
                    "end; " +
                    "local lastIds = redis.call('ZREVRANGE', KEYS[4], 0, 0); " +
                    "local wm = (#lastIds > 0) and lastIds[1] or '0'; " +
                    "local newEpoch = tostring(redis.call('INCR', KEYS[3])); " +
                    "redis.call('DEL', KEYS[5], KEYS[6], KEYS[7]); " +
                    "redis.call('HSET', KEYS[2], 'roundEpoch', newEpoch, 'watermarkMaxId', wm, " +
                    "  'cursor', '', 'mainDone', '0', 'scannedTotal', '0'); " +
                    "return {'OK', newEpoch, wm, '', '0', '0'}", List.class);

    /**
     * P4-FIX5-03：在锁所有权与轮次代次保护下提交本页扫描进度及暂存缺口，防止锁过期旧执行者覆盖新进度。
     * KEYS[1]=LOCK_KEY, KEYS[2]=VERIFY_STATE, KEYS[3]=VERIFY_DIR_GAPS_STAGING, KEYS[4]=VERIFY_UNKNOWN_GAPS_STAGING
     * ARGV[1]=lockToken, ARGV[2]=expectedEpoch, ARGV[3]=newCursor, ARGV[4]=mainDone, ARGV[5]=addScanned, ARGV[6..]=badPairs
     */
    private static final DefaultRedisScript<Long> COMMIT_VERIFY_PROGRESS_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end; " +
                    "if redis.call('HGET', KEYS[2], 'roundEpoch') ~= ARGV[2] then return 0 end; " +
                    "if ARGV[3] ~= '' then redis.call('HSET', KEYS[2], 'cursor', ARGV[3]); end; " +
                    "redis.call('HSET', KEYS[2], 'mainDone', ARGV[4]); " +
                    "redis.call('HINCRBY', KEYS[2], 'scannedTotal', tonumber(ARGV[5]) or 0); " +
                    "for i = 6, #ARGV, 2 do " +
                    "  local idStr = ARGV[i]; " +
                    "  local kind = ARGV[i + 1] or ''; " +
                    "  if kind == 'U' then " +
                    "    redis.call('HSET', KEYS[4], idStr, '1'); " +
                    "  elseif string.sub(kind, 1, 2) == 'D:' then " +
                    "    redis.call('HSET', KEYS[3], idStr, string.sub(kind, 3)); " +
                    "  end; " +
                    "end; " +
                    "return 1", Long.class);

    /**
     * P4-FIX5-03：分页复核已扫描区间内的受影响脏 ID（补写/刷盘/隔离/回放），按锁所有权与轮次代次原子更新暂存缺口并移出脏集。
     * KEYS[1]=LOCK_KEY, KEYS[2]=VERIFY_STATE, KEYS[3]=VERIFY_DIRTY, KEYS[4]=PENDING_IDS,
     * KEYS[5]=PENDING_META, KEYS[6]=BACKFILL_ANOMALIES, KEYS[7]=VERIFY_DIR_GAPS_STAGING, KEYS[8]=VERIFY_UNKNOWN_GAPS_STAGING
     * ARGV[1]=lockToken, ARGV[2]=expectedEpoch, ARGV[3]=limit, ARGV[4]=pendingDirPrefix
     * 返回：剩余脏集数量（>=0）；-1 表示锁丢失或轮次失效。
     */
    private static final DefaultRedisScript<Long> RECHECK_DIRTY_IDS_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return -1 end; " +
                    "if redis.call('HGET', KEYS[2], 'roundEpoch') ~= ARGV[2] then return -1 end; " +
                    "local limit = tonumber(ARGV[3]) or 500; " +
                    "local dirPrefix = ARGV[4] or ''; " +
                    "local dirtyIds = redis.call('ZRANGE', KEYS[3], 0, limit - 1); " +
                    "for i = 1, #dirtyIds do " +
                    "  local idStr = dirtyIds[i]; " +
                    "  redis.call('HDEL', KEYS[7], idStr); " +
                    "  redis.call('HDEL', KEYS[8], idStr); " +
                    "  if redis.call('ZSCORE', KEYS[4], idStr) ~= false then " +
                    "    local isUnknown = (redis.call('HEXISTS', KEYS[6], idStr) == 1); " +
                    "    local meta = redis.call('HGET', KEYS[5], idStr); " +
                    "    if not meta then " +
                    "      isUnknown = true; " +
                    "    else " +
                    "      local sId, rId = string.match(meta, '^(%d+):(%d+):'); " +
                    "      if not sId or not rId then " +
                    "        isUnknown = true; " +
                    "      elseif not isUnknown then " +
                    "        local dirField = sId .. ':' .. rId; " +
                    "        if redis.call('ZSCORE', dirPrefix .. ':' .. dirField, idStr) == false then " +
                    "          redis.call('HSET', KEYS[7], idStr, dirField); " +
                    "        end; " +
                    "      end; " +
                    "    end; " +
                    "    if isUnknown then redis.call('HSET', KEYS[8], idStr, '1'); end; " +
                    "  end; " +
                    "  redis.call('ZREM', KEYS[3], idStr); " +
                    "end; " +
                    "return redis.call('ZCARD', KEYS[3])", Long.class);

    /**
     * P4-FIX5-03：发布高水位核查结果时原子校验锁所有权、轮次代次、主扫描完成且受影响脏集/变更序号全部覆盖，禁止忽略并发变更。
     * KEYS[1]=LOCK_KEY, KEYS[2]=VERIFY_STATE, KEYS[3]=VERIFY_DIRTY, KEYS[4]=VERIFY_DIRTY_SEQ,
     * KEYS[5]=VERIFY_DIR_GAPS_STAGING, KEYS[6]=VERIFY_UNKNOWN_GAPS_STAGING, KEYS[7]=INDEX_VERSION,
     * KEYS[8]=INDEX_HEALTH, KEYS[9]=DIR_GAPS, KEYS[10]=PENDING_IDS, KEYS[11]=PENDING_META
     * ARGV[1]=lockToken, ARGV[2]=expectedEpoch, ARGV[3]=expectedDirtySeq, ARGV[4]=ttlSeconds, ARGV[5]=nowMs, ARGV[6]=publishSnapshot('1'/'0')
     * 返回：1=已原子完成并发布（或开关关闭完成清状态）；0=锁丢失/轮次变更/发布前有并发低位变更。
     */
    private static final DefaultRedisScript<Long> PUBLISH_VERIFY_ROUND_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end; " +
                    "if redis.call('HGET', KEYS[2], 'roundEpoch') ~= ARGV[2] then return 0 end; " +
                    "if redis.call('HGET', KEYS[2], 'mainDone') ~= '1' then return 0 end; " +
                    "if redis.call('ZCARD', KEYS[3]) > 0 then return 0 end; " +
                    "local curDirtySeq = redis.call('GET', KEYS[4]) or '0'; " +
                    "if curDirtySeq ~= ARGV[3] then return 0 end; " +
                    "local wm = redis.call('HGET', KEYS[2], 'watermarkMaxId') or '0'; " +
                    "local curVer = redis.call('GET', KEYS[7]) or '0'; " +
                    "local pendingCount = redis.call('ZCARD', KEYS[10]); " +
                    "local metaCount = redis.call('HLEN', KEYS[11]); " +
                    "local unknownKeys = redis.call('HKEYS', KEYS[6]); " +
                    "local unknownCount = #unknownKeys; " +
                    "local unknownMin = nil; " +
                    "for i = 1, unknownCount do " +
                    "  local n = tonumber(unknownKeys[i]); " +
                    "  if n and (not unknownMin or n < unknownMin) then unknownMin = n; end; " +
                    "end; " +
                    "local dirRaw = redis.call('HGETALL', KEYS[5]); " +
                    "local dirMinMap = {}; " +
                    "local missingDirCount = 0; " +
                    "local minUnindexed = unknownMin; " +
                    "for i = 1, #dirRaw, 2 do " +
                    "  local idNum = tonumber(dirRaw[i]); " +
                    "  local dirField = dirRaw[i + 1]; " +
                    "  if idNum and dirField then " +
                    "    missingDirCount = missingDirCount + 1; " +
                    "    if not minUnindexed or idNum < minUnindexed then minUnindexed = idNum; end; " +
                    "    local prev = dirMinMap[dirField]; " +
                    "    if not prev or idNum < prev then dirMinMap[dirField] = idNum; end; " +
                    "  end; " +
                    "end; " +
                    "local healthy = (unknownCount == 0 and missingDirCount == 0) and '1' or '0'; " +
                    "if ARGV[6] == '1' then " +
                    "  redis.call('DEL', KEYS[8], KEYS[9]); " +
                    "  redis.call('HSET', KEYS[8], " +
                    "    'version', curVer, " +
                    "    'verifiedMaxId', wm, " +
                    "    'healthy', healthy, " +
                    "    'minUnindexedId', minUnindexed and tostring(minUnindexed) or '', " +
                    "    'unknownMinUnindexedId', unknownMin and tostring(unknownMin) or '', " +
                    "    'missingMetaCount', tostring(unknownCount), " +
                    "    'missingDirCount', tostring(missingDirCount), " +
                    "    'staleMetaCount', tostring(math.max(0, metaCount - pendingCount)), " +
                    "    'anomalyCount', tostring(unknownCount), " +
                    "    'pendingCount', tostring(pendingCount), " +
                    "    'verifiedAtMs', ARGV[5]); " +
                    "  local ttl = tonumber(ARGV[4]) or 30; " +
                    "  redis.call('EXPIRE', KEYS[8], ttl); " +
                    "  local hasDirGaps = false; " +
                    "  for df, minId in pairs(dirMinMap) do " +
                    "    redis.call('HSET', KEYS[9], df, tostring(minId)); " +
                    "    hasDirGaps = true; " +
                    "  end; " +
                    "  if hasDirGaps then redis.call('EXPIRE', KEYS[9], ttl); end; " +
                    "end; " +
                    "redis.call('DEL', KEYS[2], KEYS[3], KEYS[5], KEYS[6]); " +
                    "return 1", Long.class);

    /**
     * P4-FIX4-04(P2-01 & P2-02)：核查前后索引版本一致才原子发布健康快照与按方向缺口表；期间发生任何变更则拒绝发布旧快照。
     */
    private static final DefaultRedisScript<Long> PUBLISH_PENDING_INDEX_HEALTH_IF_VERSION_MATCHES = new DefaultRedisScript<>(
            "local curVer = redis.call('GET', KEYS[1]) or '0'; " +
                    "if curVer ~= ARGV[1] then return 0 end; " +
                    "redis.call('DEL', KEYS[2], KEYS[3]); " +
                    "redis.call('HSET', KEYS[2], " +
                    "  'version', curVer, " +
                    "  'verifiedMaxId', ARGV[12], " +
                    "  'healthy', ARGV[3], " +
                    "  'minUnindexedId', ARGV[4], " +
                    "  'unknownMinUnindexedId', ARGV[5], " +
                    "  'missingMetaCount', ARGV[6], " +
                    "  'missingDirCount', ARGV[7], " +
                    "  'staleMetaCount', ARGV[8], " +
                    "  'anomalyCount', ARGV[9], " +
                    "  'pendingCount', ARGV[10], " +
                    "  'verifiedAtMs', ARGV[11]); " +
                    "local ttl = tonumber(ARGV[2]) or 30; " +
                    "redis.call('EXPIRE', KEYS[2], ttl); " +
                    "local hasDirGaps = false; " +
                    "for i = 13, #ARGV, 2 do " +
                    "  redis.call('HSET', KEYS[3], ARGV[i], ARGV[i + 1]); " +
                    "  hasDirGaps = true; " +
                    "end; " +
                    "if hasDirGaps then redis.call('EXPIRE', KEYS[3], ttl); end; " +
                    "return 1", Long.class);

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PoisonMessageRecord {
        private Long id;
        private PrivateMessage message;
        private String rawJson;
        private String errorReason;
        private long isolatedAtMs;
        private int replayAttempts;
        private Long sendId;
        private Long recvId;
        private String convKey;
        private Long seqNo;

        public PoisonMessageRecord(Long id, PrivateMessage message, String rawJson,
                                   String errorReason, long isolatedAtMs, int replayAttempts) {
            this(id, message, rawJson, errorReason, isolatedAtMs, replayAttempts,
                    message != null ? message.getSendId() : null,
                    message != null ? message.getRecvId() : null,
                    message != null ? message.getConvKey() : null,
                    message != null ? message.getSeqNo() : null);
        }
    }

    public record PendingMeta(Long sendId, Long recvId, String convKey, Long seqNo) {
        static PendingMeta parse(String raw) {
            if (StrUtil.isBlank(raw)) {
                return null;
            }
            int bar = raw.indexOf('|');
            String dirPart = bar >= 0 ? raw.substring(0, bar) : raw;
            Long seq = null;
            if (bar >= 0 && bar + 1 < raw.length()) {
                try {
                    seq = Long.parseLong(raw.substring(bar + 1));
                } catch (NumberFormatException ignored) {
                    seq = null;
                }
            }
            String[] parts = dirPart.split(":", -1);
            if (parts.length < 3) {
                return null;
            }
            try {
                Long sendId = StrUtil.isBlank(parts[0]) ? null : Long.parseLong(parts[0]);
                Long recvId = StrUtil.isBlank(parts[1]) ? null : Long.parseLong(parts[1]);
                String convKey = StrUtil.isBlank(parts[2]) ? null : parts[2];
                return new PendingMeta(sendId, recvId, convKey, seq);
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    public static String buildPendingMetaPrefix(Long sendId, Long recvId, String convKey) {
        if (sendId == null || recvId == null) {
            return "";
        }
        String ck = StrUtil.isNotBlank(convKey)
                ? convKey : (Math.min(sendId, recvId) + "_" + Math.max(sendId, recvId));
        return sendId + ":" + recvId + ":" + ck;
    }

    public static String pendingDirKey(Long sendId, Long recvId) {
        return StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR, sendId, recvId);
    }

    public static String dlqDirKey(Long sendId, Long recvId) {
        return StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_DLQ_DIR, sendId, recvId);
    }

    public static String dlqSeqKey(String convKey) {
        return StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_DLQ_SEQ, convKey);
    }

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final RedissonClient redisson;
    private final RedisTemplate<String, Object> redisTemplate;

    @Autowired(required = false)
    private MessageObservabilityMetrics observabilityMetrics;

    private final AtomicInteger consecutiveFlushFailures = new AtomicInteger();
    private final AtomicLong lastFlushSuccessMs = new AtomicLong(System.currentTimeMillis());
    private volatile double workerUtilization = 0.0;
    private volatile long lastWorkerWindowStartNanos = System.nanoTime();
    private final AtomicLong workerBusyNanosInWindow = new AtomicLong();
    private final AtomicLong lastMysqlRowLockWaits = new AtomicLong(-1L);
    private final AtomicLong lastMysqlRowLockTimeMs = new AtomicLong(-1L);

    /**
     * P4-00 分片扩展点预留（决策 5：P4.1 默认单队列 shards=1，保留原 Key 零迁移风险；P4.2 按压测结果评估是否开启 4/8/16 分片）。
     */
    @FunctionalInterface
    public interface PendingQueuePartitioner {
        int shardFor(String convKey, int shardCount);
    }

    private volatile int shardCount = 1;
    private volatile PendingQueuePartitioner partitioner = (convKey, count) -> {
        if (count <= 1 || convKey == null || convKey.isEmpty()) {
            return 0;
        }
        return (convKey.hashCode() & Integer.MAX_VALUE) % count;
    };

    void setObservabilityMetrics(MessageObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    public int getShardCount() {
        return shardCount;
    }

    void setShardConfig(int shardCount, PendingQueuePartitioner partitioner) {
        this.shardCount = Math.max(1, shardCount);
        if (partitioner != null) {
            this.partitioner = partitioner;
        }
    }

    int resolveShard(String convKey) {
        return shardCount <= 1 ? 0 : partitioner.shardFor(convKey, shardCount);
    }

    String pendingHashKey(int shard) {
        return shardCount <= 1 ? RedisKey.IM_PRIVATE_MESSAGE_PENDING
                : (RedisKey.IM_PRIVATE_MESSAGE_PENDING + ":" + shard);
    }

    String pendingIdsKey(int shard) {
        return shardCount <= 1 ? RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS
                : (RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS + ":" + shard);
    }

    String batchLockKey(int shard) {
        return shardCount <= 1 ? RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH
                : (RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH + ":" + shard);
    }

    public long getPendingCount() {
        Long count = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
        return count == null ? 0L : count;
    }

    /** 返回当前待刷库队列中最老消息的滞留年龄（毫秒）；队列为空返回 0。 */
    public long getOldestPendingAgeMs() {
        Set<String> minIds = redis.opsForZSet().range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, 0);
        if (minIds == null || minIds.isEmpty()) {
            return 0L;
        }
        Long minId = parseLong(minIds.iterator().next());
        if (minId == null) {
            return 0L;
        }
        PrivateMessage oldest = findPending(minId);
        if (oldest == null || oldest.getSendTime() == null) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - oldest.getSendTime().getTime());
    }

    public int getConsecutiveFlushFailures() {
        return consecutiveFlushFailures.get();
    }

    public long getLastFlushSuccessMs() {
        return lastFlushSuccessMs.get();
    }

    public long getDlqCount() {
        Long count = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_DLQ);
        return count == null ? 0L : count;
    }

    public double getWorkerUtilization() {
        return workerUtilization;
    }

    private void recordWorkerBusy(long busyNanos) {
        long busy = workerBusyNanosInWindow.addAndGet(Math.max(0L, busyNanos));
        long now = System.nanoTime();
        long elapsed = now - lastWorkerWindowStartNanos;
        if (elapsed >= TimeUnit.SECONDS.toNanos(1)) {
            workerUtilization = Math.min(1.0, (double) busy / Math.max(1L, elapsed));
            workerBusyNanosInWindow.set(0L);
            lastWorkerWindowStartNanos = now;
        }
    }

    private void lockWithMetrics(RLock lock, String op) {
        long start = System.nanoTime();
        lock.lock();
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateBatchLockWait(op, System.nanoTime() - start);
        }
    }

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
        String dirKey = (message.getSendId() != null && message.getRecvId() != null)
                ? pendingDirKey(message.getSendId(), message.getRecvId()) : "";
        String metaPrefix = buildPendingMetaPrefix(message.getSendId(), message.getRecvId(), message.getConvKey());
        String localIdField = localIdIndexField(message.getConvKey(), message.getSendId(), message.getLocalId());
        List<String> keys = List.of(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, seqKey, maxIdKey, dirKey,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ);
        message.setId(null);
        message.setSeqNo(null);
        String json = JSON.toJSONString(message);
        String prefix = json.length() > 2 ? json.substring(0, json.length() - 1) + "," : "{";
        String ttl = Long.toString(maxIdTtlSeconds);
        for (int attempt = 0; attempt < 4; attempt++) {
            long luaStart = System.nanoTime();
            List<?> result = redis.execute(ENQUEUE, keys, prefix, ttl, metaPrefix, localIdField);
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateLuaDuration("enqueue", System.nanoTime() - luaStart);
            }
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

    /** P4-07 批量查询暂存区待写消息，避免送达回执超时扫描逐条 N+1 查 Redis。 */
    public Map<Long, PrivateMessage> findPendingBatch(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Long> idList = new ArrayList<>(new LinkedHashSet<>(ids));
        List<Object> fields = idList.stream().map(String::valueOf).collect(Collectors.toList());
        List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
        if (payloads == null) {
            return Collections.emptyMap();
        }
        Map<Long, PrivateMessage> result = new HashMap<>(idList.size());
        for (int i = 0; i < idList.size() && i < payloads.size(); i++) {
            Object json = payloads.get(i);
            if (json != null) {
                PrivateMessage msg = JSON.parseObject(json.toString(), PrivateMessage.class);
                if (msg != null) {
                    msg.setId(idList.get(i));
                    result.put(idList.get(i), msg);
                }
            }
        }
        return result;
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
        lockWithMetrics(lock, "update_status");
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

    /**
     * P4-02 原子条件更新暂存副本状态：仅当暂存消息存在且当前状态不等于 {@code targetStatus} 时更新并返回 true。
     */
    public boolean updatePendingStatusIfNot(Long id, Integer targetStatus) {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lockWithMetrics(lock, "update_status");
        try {
            PrivateMessage message = findPending(id);
            if (message == null || targetStatus.equals(message.getStatus())) {
                return false;
            }
            message.setStatus(targetStatus);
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
        long busyNanos = 0L;
        try {
            // 每批之间释放锁，让回执、撤回等操作有机会插入
            while (System.currentTimeMillis() < deadline) {
                long lockWaitStart = System.nanoTime();
                if (!lock.tryLock()) {
                    if (observabilityMetrics != null) {
                        observabilityMetrics.recordPrivateBatchLockWait("flush_contended",
                                System.nanoTime() - lockWaitStart);
                    }
                    return;
                }
                if (observabilityMetrics != null) {
                    observabilityMetrics.recordPrivateBatchLockWait("flush", System.nanoTime() - lockWaitStart);
                }
                int flushed;
                long batchStart = System.nanoTime();
                try {
                    flushed = flushBatch();
                    consecutiveFlushFailures.set(0);
                    lastFlushSuccessMs.set(System.currentTimeMillis());
                    if (observabilityMetrics != null && flushed > 0) {
                        observabilityMetrics.recordPrivateBatchFlush(System.nanoTime() - batchStart, flushed, true);
                    }
                } catch (Exception e) {
                    consecutiveFlushFailures.incrementAndGet();
                    if (observabilityMetrics != null) {
                        observabilityMetrics.recordPrivateBatchFlush(System.nanoTime() - batchStart, 0, false);
                    }
                    log.error("私聊消息批量入库失败，待写消息保留以便重试", e);
                    return;
                } finally {
                    busyNanos += System.nanoTime() - batchStart;
                    lock.unlock();
                }
                if (flushed < BATCH_SIZE) {
                    break;
                }
            }
        } finally {
            // P2-05：无论忙碌、争锁、失败还是空闲，统一结算 Worker 利用率窗口
            recordWorkerBusy(busyNanos);
        }
    }

    /** 固定本次读取的最大 ID，单批重新取锁，持续写入不会延长本次请求。 */
    public void flushConversation(Long userId, Long friendId) {
        flushScope(pendingDirKey(userId, friendId), 0, Long.MAX_VALUE);
        if (!userId.equals(friendId)) {
            flushScope(pendingDirKey(friendId, userId), 0, Long.MAX_VALUE);
        }
    }

    public long flushOffline(Long userId, long afterId) {
        String raw = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER);
        if (raw == null) {
            initializeCounter();
            raw = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER);
        }
        long upper = Long.parseLong(raw);
        flushScope(USER_PENDING + userId, Math.max(0, afterId), upper);
        return upper;
    }

    private static final DefaultRedisScript<Long> SCOPE_UPPER = new DefaultRedisScript<>("""
            local n = redis.call('ZCARD', KEYS[1])
            if n ~= tonumber(redis.call('HGET', KEYS[2], KEYS[1]) or '0') then return -1 end
            return tonumber(redis.call('ZRANGE', KEYS[1], -1, -1)[1] or '0')
            """, Long.class);

    private void flushScope(String key, long afterId, long maxId) {
        Long last = redis.execute(SCOPE_UPPER, List.of(key, SCOPE_COUNTS));
        if (last == null || last < 0) {
            throw new IllegalStateException("暂存索引未就绪，请稍后重试");
        }
        long upper = Math.min(last, maxId);
        long cursor = afterId;
        while (cursor < upper) {
            RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
            lockWithMetrics(lock, "flush_scope");
            try {
                // 锁内重新取 IDs，避免并发刷盘后把已经落库的消息误判为毒消息。
                Set<String> page = redis.opsForZSet().rangeByScore(key, cursor + 1, upper, 0, BATCH_SIZE);
                if (page == null || page.isEmpty()) return;
                flushBatch(page);
                cursor = page.stream().mapToLong(Long::parseLong).max().orElseThrow();
            } finally {
                lock.unlock();
            }
        }
    }

    /** 显式全量排空入口，仅供后台维护使用。 */
    public void flushPending() {
        // P4-09 无暂存快路径：零待写消息时跳过全局分布式锁竞争
        if (!hasPending()) {
            return;
        }
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
        lockWithMetrics(lock, "flush_pending");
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
     * 一批回执（可能来自多个接收者）只加一次锁、一次 HMGET/HMSET、一条 UPDATE；每个 (id, recvId) 独立生效，
     * 防止同批中异常客户端上报非本人 id 通过 putIfAbsent 覆盖真实接收者回执。
     */
    public void markDeliveredByReceiver(Map<Long, ? extends Collection<Long>> idsByRecv) {
        Map<Long, Set<Long>> recvsById = new LinkedHashMap<>();
        List<long[]> pairs = new ArrayList<>();
        if (idsByRecv != null) {
            idsByRecv.forEach((recvId, ids) -> {
                if (recvId == null || ids == null) {
                    return;
                }
                for (Long id : ids) {
                    if (id == null) {
                        continue;
                    }
                    if (recvsById.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(recvId)) {
                        pairs.add(new long[]{id, recvId});
                    }
                }
            });
        }
        if (pairs.isEmpty()) {
            return;
        }
        List<Object> fields = recvsById.keySet().stream().map(String::valueOf).collect(Collectors.toList());
        // P5-OPT-02：无锁预检暂存区。消息入队先于投递、移出暂存区严格晚于 MySQL INSERT 提交，
        // 因此无锁 HMGET 全部为 null 的消息已必然落库，无需争抢全局批量锁，直接更新 MySQL。
        List<Object> preCheck = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
        List<Object> stagedFields = null;
        if (preCheck != null) {
            for (int i = 0; i < preCheck.size() && i < fields.size(); i++) {
                if (preCheck.get(i) != null) {
                    if (stagedFields == null) {
                        stagedFields = new ArrayList<>();
                    }
                    stagedFields.add(fields.get(i));
                }
            }
        }
        if (stagedFields != null && !stagedFields.isEmpty()) {
            RLock lock = redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH);
            lockWithMetrics(lock, "mark_delivered");
            try {
                updateStagedToDelivered(stagedFields, recvsById);
            } finally {
                lock.unlock();
            }
        }
        for (int from = 0; from < pairs.size(); from += BATCH_SIZE) {
            List<long[]> chunk = pairs.subList(from, Math.min(from + BATCH_SIZE, pairs.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "(?,?)"));
            List<Object> args = new ArrayList<>(chunk.size() * 2 + 2);
            args.add(MessageStatus.DELIVERED.code());
            args.add(MessageStatus.PENDING.code());
            for (long[] pair : chunk) {
                args.add(pair[0]);
                args.add(pair[1]);
            }
            jdbc.update("UPDATE im_private_message SET status=? WHERE status=? AND (id,recv_id) IN ("
                    + placeholders + ")", args.toArray());
        }
    }

    /** Caller holds the batch lock. recvsById == null skips the receiver check. */
    private void updateStagedToDelivered(List<Object> fields, Map<Long, Set<Long>> recvsById) {
        List<Object> staged = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
        Map<String, String> updates = new HashMap<>();
        for (int i = 0; i < fields.size(); i++) {
            Object json = staged.get(i);
            if (json == null) {
                continue;
            }
            PrivateMessage message = JSON.parseObject(json.toString(), PrivateMessage.class);
            if (recvsById != null) {
                Set<Long> allowedRecvs = recvsById.get(Long.valueOf(fields.get(i).toString()));
                if (allowedRecvs == null || !allowedRecvs.contains(message.getRecvId())) {
                    continue;
                }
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

    /** Returns the number of rows written (healthy rows persisted). */
    private int flushBatch() {
        Set<String> ids = redis.opsForZSet().range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, BATCH_SIZE - 1);
        return flushBatch(ids);
    }

    private int flushBatch(Set<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        List<Object> fields = new ArrayList<>(ids);
        List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
        List<PrivateMessage> messages = new ArrayList<>(ids.size());
        for (int i = 0; i < fields.size(); i++) {
            String idStr = fields.get(i).toString();
            Object json = payloads.get(i);
            if (json == null) {
                isolateRawPoison(idStr, null, "私聊待写消息缺少内容");
                continue;
            }
            try {
                PrivateMessage message = JSON.parseObject(json.toString(), PrivateMessage.class);
                if (message == null || message.getSendId() == null || message.getRecvId() == null
                        || message.getSendTime() == null) {
                    isolateRawPoison(idStr, json.toString(), "私聊待写消息关键字段缺失");
                    continue;
                }
                message.setId(Long.valueOf(idStr));
                messages.add(message);
            } catch (Exception e) {
                isolateRawPoison(idStr, json.toString(), "私聊待写消息JSON反序列化失败: " + e.getMessage());
            }
        }
        if (messages.isEmpty()) {
            return 0;
        }
        overlayLatestReadStatus(messages);
        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeInsertMs > 0) {
            sleepQuietly(BenchRuntimeConfig.holdFlushBeforeInsertMs);
        }
        List<PrivateMessage> persisted = persistWithPoisonIsolation(messages);
        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.holdFlushBeforeAckMs > 0) {
            sleepQuietly(BenchRuntimeConfig.holdFlushBeforeAckMs);
        }
        if (!persisted.isEmpty()) {
            ackFlushedMessages(persisted);
            BenchRuntimeConfig.recordPrivateBatch(persisted.size());
        }
        return persisted.size();
    }

    private void overlayLatestReadStatus(List<PrivateMessage> messages) {
        List<String> readKeys = messages.stream().map(message -> StrUtil.join(":",
                        RedisKey.IM_PRIVATE_READED_POSITION, message.getSendId(), message.getRecvId()))
                .collect(Collectors.toList());
        List<String> positions = redis.opsForValue().multiGet(readKeys);
        for (int i = 0; i < messages.size(); i++) {
            PrivateMessage message = messages.get(i);
            if (MessageStatus.RECALL.code().equals(message.getStatus())) {
                continue;
            }
            String posRaw = (positions != null && i < positions.size()) ? positions.get(i) : null;
            Long position = parseLong(posRaw);
            if (position != null && message.getId() != null && message.getId() <= position) {
                message.setStatus(MessageStatus.READED.code());
            }
        }
    }

    /**
     * P4-03 毒消息确定性异常隔离：批量 INSERT 遇到 DataIntegrityViolationException 时二分拆分，
     * 健康消息正常落库并 ACK，确定性失败的毒消息转入 DLQ 并登记会话方向级未修复边界，
     * 绝不阻塞其他会话落库，也不将毒消息视为成功落库；瞬态 DB 异常仍向上抛出等待重试。
     */
    private List<PrivateMessage> persistWithPoisonIsolation(List<PrivateMessage> messages) {
        try {
            insertBatch(messages);
            return messages;
        } catch (DataIntegrityViolationException e) {
            if (messages.size() == 1) {
                isolatePoisonMessage(messages.get(0), e);
                return Collections.emptyList();
            }
            int mid = messages.size() / 2;
            List<PrivateMessage> persisted = new ArrayList<>(messages.size());
            persisted.addAll(persistWithPoisonIsolation(messages.subList(0, mid)));
            persisted.addAll(persistWithPoisonIsolation(messages.subList(mid, messages.size())));
            return persisted;
        }
    }

    void ackFlushedMessages(List<PrivateMessage> persisted) {
        if (persisted == null || persisted.isEmpty()) {
            return;
        }
        Object[] args = new Object[persisted.size() * 3];
        int idx = 0;
        for (PrivateMessage m : persisted) {
            String dirKey = (m.getSendId() != null && m.getRecvId() != null)
                    ? pendingDirKey(m.getSendId(), m.getRecvId()) : "";
            String convKey = StrUtil.isNotBlank(m.getConvKey())
                    ? m.getConvKey()
                    : (m.getSendId() != null && m.getRecvId() != null
                    ? Math.min(m.getSendId(), m.getRecvId()) + "_" + Math.max(m.getSendId(), m.getRecvId())
                    : "");
            args[idx++] = m.getId().toString();
            args[idx++] = localIdIndexField(convKey, m.getSendId(), m.getLocalId());
            args[idx++] = dirKey;
        }
        long ackLuaStart = System.nanoTime();
        // P5-OPT-01：整批合并为单次 Lua 原子清理全局 Pending、方向/用户索引、元数据与 localId 索引
        redis.execute(
                ACK_FLUSHED_BATCH_ATOMIC,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ),
                args
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateLuaDuration("ack", System.nanoTime() - ackLuaStart);
        }
    }

    private void isolatePoisonMessage(PrivateMessage message, Exception cause) {
        String idStr = message.getId().toString();
        String reason = StrUtil.sub(StrUtil.blankToDefault(cause.getMessage(), cause.getClass().getSimpleName()), 0, 500);
        String convKey = StrUtil.isNotBlank(message.getConvKey())
                ? message.getConvKey()
                : (message.getSendId() != null && message.getRecvId() != null
                ? Math.min(message.getSendId(), message.getRecvId()) + "_" + Math.max(message.getSendId(), message.getRecvId())
                : null);
        PoisonMessageRecord record = new PoisonMessageRecord(
                message.getId(), message, JSON.toJSONString(message), reason, System.currentTimeMillis(), 0,
                message.getSendId(), message.getRecvId(), convKey, message.getSeqNo());
        String pendingDir = (message.getSendId() != null && message.getRecvId() != null)
                ? pendingDirKey(message.getSendId(), message.getRecvId()) : "";
        String dlqDir = (message.getSendId() != null && message.getRecvId() != null)
                ? dlqDirKey(message.getSendId(), message.getRecvId()) : "";
        String dlqSeq = StrUtil.isNotBlank(convKey) ? dlqSeqKey(convKey) : "";
        String localIdField = localIdIndexField(convKey, message.getSendId(), message.getLocalId());
        long seqScore = message.getSeqNo() != null ? message.getSeqNo() : 0L;
        redis.execute(
                ISOLATE_POISON_ATOMIC,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        pendingDir,
                        dlqDir,
                        dlqSeq,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ),
                idStr,
                Long.toString(message.getId()),
                Long.toString(seqScore),
                JSON.toJSONString(record),
                localIdField
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivatePoisonEvent("isolated");
        }
        log.error("私聊毒消息已原子隔离至DLQ（不视为已落库）, msgId={}, convKey={}, seqNo={}, sendId={}, recvId={}, reason={}",
                message.getId(), convKey, message.getSeqNo(), message.getSendId(), message.getRecvId(), reason);
    }

    private void isolateRawPoison(String idStr, String rawJson, String reason) {
        Long id = parseLong(idStr);
        // P1-06：即使待写 JSON 损坏，也从独立元数据 IM_PRIVATE_MESSAGE_PENDING_META 还原方向、会话键与序号
        Object metaRaw = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, idStr);
        PendingMeta meta = metaRaw == null ? null : PendingMeta.parse(metaRaw.toString());
        Long sendId = meta != null ? meta.sendId() : null;
        Long recvId = meta != null ? meta.recvId() : null;
        String convKey = meta != null ? meta.convKey() : null;
        Long seqNo = meta != null ? meta.seqNo() : null;
        PoisonMessageRecord record = new PoisonMessageRecord(
                id, null, rawJson, StrUtil.sub(reason, 0, 500), System.currentTimeMillis(), 0,
                sendId, recvId, convKey, seqNo);
        String pendingDir = (sendId != null && recvId != null) ? pendingDirKey(sendId, recvId) : "";
        String dlqDir = (sendId != null && recvId != null) ? dlqDirKey(sendId, recvId) : "";
        String dlqSeq = StrUtil.isNotBlank(convKey) ? dlqSeqKey(convKey) : "";
        long idScore = id != null ? id : 0L;
        long seqScore = seqNo != null ? seqNo : 0L;
        redis.execute(
                ISOLATE_POISON_ATOMIC,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        pendingDir,
                        dlqDir,
                        dlqSeq,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ),
                idStr,
                Long.toString(idScore),
                Long.toString(seqScore),
                JSON.toJSONString(record),
                ""
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivatePoisonEvent("isolated");
        }
        log.error("私聊损坏暂存记录已原子隔离至DLQ, msgId={}, convKey={}, seqNo={}, sendId={}, recvId={}, reason={}",
                idStr, convKey, seqNo, sendId, recvId, reason);
    }

    /**
     * P4-03 毒消息修复重放：修复后重新落库（同步叠加 Redis 最新已读水位），仅在 DB 接受后才通过 Lua 原子清理 DLQ 与方向/缺口索引。
     */
    public boolean replayDlqMessage(Long id, UnaryOperator<PrivateMessage> repairer) {
        if (id == null) {
            return false;
        }
        String idStr = id.toString();
        Object raw = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_DLQ, idStr);
        if (raw == null) {
            return false;
        }
        PoisonMessageRecord record = JSON.parseObject(raw.toString(), PoisonMessageRecord.class);
        PrivateMessage candidate = record != null ? record.getMessage() : null;
        if (candidate == null && record != null && StrUtil.isNotBlank(record.getRawJson())) {
            try {
                candidate = JSON.parseObject(record.getRawJson(), PrivateMessage.class);
            } catch (Exception ignored) {
                candidate = null;
            }
        }
        if (candidate == null && record != null) {
            candidate = new PrivateMessage();
            candidate.setSendId(record.getSendId());
            candidate.setRecvId(record.getRecvId());
            candidate.setConvKey(record.getConvKey());
            candidate.setSeqNo(record.getSeqNo());
        }
        if (candidate == null) {
            return false;
        }
        candidate.setId(id);
        PrivateMessage repaired = repairer != null ? repairer.apply(candidate) : candidate;
        if (repaired == null) {
            return false;
        }
        repaired.setId(id);
        if (repaired.getSendId() == null && record != null) {
            repaired.setSendId(record.getSendId());
        }
        if (repaired.getRecvId() == null && record != null) {
            repaired.setRecvId(record.getRecvId());
        }
        if (StrUtil.isBlank(repaired.getConvKey())) {
            if (record != null && StrUtil.isNotBlank(record.getConvKey())) {
                repaired.setConvKey(record.getConvKey());
            } else if (repaired.getSendId() != null && repaired.getRecvId() != null) {
                repaired.setConvKey(Math.min(repaired.getSendId(), repaired.getRecvId())
                        + "_" + Math.max(repaired.getSendId(), repaired.getRecvId()));
            }
        }
        if (repaired.getSeqNo() == null && record != null) {
            repaired.setSeqNo(record.getSeqNo());
        }
        overlayLatestReadStatus(List.of(repaired));
        try {
            insertBatch(List.of(repaired));
        } catch (Exception e) {
            PoisonMessageRecord updated = new PoisonMessageRecord(
                    id, repaired, JSON.toJSONString(repaired),
                    StrUtil.sub(StrUtil.blankToDefault(e.getMessage(), e.getClass().getSimpleName()), 0, 500),
                    record != null ? record.getIsolatedAtMs() : System.currentTimeMillis(),
                    (record != null ? record.getReplayAttempts() : 0) + 1,
                    repaired.getSendId(), repaired.getRecvId(), repaired.getConvKey(), repaired.getSeqNo());
            redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_DLQ, idStr, JSON.toJSONString(updated));
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivatePoisonEvent("replay_failed");
            }
            log.warn("私聊毒消息重放失败，继续保留在DLQ, msgId={}", id, e);
            return false;
        }
        Long sendId = repaired.getSendId() != null ? repaired.getSendId() : (record != null ? record.getSendId() : null);
        Long recvId = repaired.getRecvId() != null ? repaired.getRecvId() : (record != null ? record.getRecvId() : null);
        String convKey = StrUtil.isNotBlank(repaired.getConvKey())
                ? repaired.getConvKey() : (record != null ? record.getConvKey() : null);
        String dlqDir = (sendId != null && recvId != null) ? dlqDirKey(sendId, recvId) : "";
        String pendingDir = (sendId != null && recvId != null) ? pendingDirKey(sendId, recvId) : "";
        String dlqSeq = StrUtil.isNotBlank(convKey) ? dlqSeqKey(convKey) : "";
        String origLocalId = (record != null && record.getMessage() != null && StrUtil.isNotBlank(record.getMessage().getLocalId()))
                ? record.getMessage().getLocalId() : repaired.getLocalId();
        String localIdField = localIdIndexField(convKey, sendId, origLocalId);
        redis.execute(
                REPLAY_DLQ_CLEANUP_ATOMIC,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        dlqDir,
                        dlqSeq,
                        pendingDir,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ),
                idStr,
                localIdField
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivatePoisonEvent("replayed");
        }
        log.info("私聊毒消息修复重放成功并原子解除方向与同步缺口阻塞, msgId={}, convKey={}, seqNo={}, sendId={}, recvId={}",
                id, convKey, repaired.getSeqNo(), sendId, recvId);
        return true;
    }

    /**
     * P1-R03：登记可扫描的撤回恢复意图（原消息状态更新前写入；若已存在则保留原记录但刷新调度时间）。
     * KEYS[1]=RECALL_PENDING_HASH, KEYS[2]=RECALL_PENDING_ZSET
     * ARGV[1]=origMsgId, ARGV[2]=taskJson, ARGV[3]=nextCheckAtMs
     */
    private static final DefaultRedisScript<Long> REGISTER_RECALL_RECOVERY = new DefaultRedisScript<>(
            "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then " +
                    "  redis.call('HSET', KEYS[1], ARGV[1], ARGV[2]); " +
                    "end; " +
                    "redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-R03：原子领取到期未完成的撤回恢复意图，并推进下次扫描时间防止多实例并发重复处理。
     * KEYS[1]=RECALL_PENDING_HASH, KEYS[2]=RECALL_PENDING_ZSET
     * ARGV[1]=nowMs, ARGV[2]=batchSize, ARGV[3]=nextCheckAtMs
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_DUE_RECALL_RECOVERY = new DefaultRedisScript<>(
            "local due = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2])); " +
                    "local res = {}; " +
                    "for i = 1, #due do " +
                    "  local id = due[i]; " +
                    "  local body = redis.call('HGET', KEYS[1], id); " +
                    "  if not body then " +
                    "    redis.call('ZREM', KEYS[2], id); " +
                    "  else " +
                    "    redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), id); " +
                    "    table.insert(res, id); " +
                    "    table.insert(res, body); " +
                    "  end; " +
                    "end; " +
                    "return res", List.class);

    /**
     * P1-R03：完成撤回通知登记或清理已放弃意图。
     * KEYS[1]=RECALL_PENDING_HASH, KEYS[2]=RECALL_PENDING_ZSET
     * ARGV[1]=origMsgId
     */
    private static final DefaultRedisScript<Long> COMPLETE_RECALL_RECOVERY = new DefaultRedisScript<>(
            "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[2], ARGV[1]); " +
                    "return 1", Long.class);

    public void registerRecallRecoveryIntent(Long originalMsgId, String taskJson, long nextCheckAtMs) {
        if (originalMsgId == null || StrUtil.isBlank(taskJson)) {
            return;
        }
        redis.execute(
                REGISTER_RECALL_RECOVERY,
                List.of(RedisKey.IM_PRIVATE_RECALL_PENDING, RedisKey.IM_PRIVATE_RECALL_PENDING_ZSET),
                originalMsgId.toString(),
                taskJson,
                Long.toString(nextCheckAtMs)
        );
    }

    public void completeRecallRecovery(Long originalMsgId) {
        if (originalMsgId == null) {
            return;
        }
        redis.execute(
                COMPLETE_RECALL_RECOVERY,
                List.of(RedisKey.IM_PRIVATE_RECALL_PENDING, RedisKey.IM_PRIVATE_RECALL_PENDING_ZSET),
                originalMsgId.toString()
        );
    }

    public Map<Long, String> claimDueRecallRecoveries(long nowMs, int limit, long nextCheckAtMs) {
        List<?> claimed = redis.execute(
                CLAIM_DUE_RECALL_RECOVERY,
                List.of(RedisKey.IM_PRIVATE_RECALL_PENDING, RedisKey.IM_PRIVATE_RECALL_PENDING_ZSET),
                Long.toString(nowMs),
                Integer.toString(Math.max(1, limit)),
                Long.toString(nextCheckAtMs)
        );
        if (claimed == null || claimed.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, String> result = new LinkedHashMap<>();
        for (int i = 0; i + 1 < claimed.size(); i += 2) {
            Long id = parseLong(claimed.get(i).toString());
            if (id != null && claimed.get(i + 1) != null) {
                result.put(id, claimed.get(i + 1).toString());
            }
        }
        return result;
    }

    private static final DefaultRedisScript<Long> RELEASE_LOCK_IF_OWNER = new DefaultRedisScript<>(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end; return 0",
            Long.class);

    public static String idempFallbackLockKey(String idempKey) {
        return idempKey + ":lock";
    }

    public boolean tryAcquireIdempFallbackLock(String idempKey, String token, long ttlMs) {
        if (StrUtil.isBlank(idempKey) || StrUtil.isBlank(token)) {
            return false;
        }
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(
                    idempFallbackLockKey(idempKey), token, Math.max(1000L, ttlMs), TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean isIdempFallbackLockOwned(String idempKey, String token) {
        if (StrUtil.isBlank(idempKey) || StrUtil.isBlank(token)) {
            return false;
        }
        try {
            return token.equals(redis.opsForValue().get(idempFallbackLockKey(idempKey)));
        } catch (Exception e) {
            return false;
        }
    }

    public void releaseIdempFallbackLock(String idempKey, String token) {
        if (StrUtil.isBlank(idempKey) || StrUtil.isBlank(token)) {
            return;
        }
        try {
            redis.execute(RELEASE_LOCK_IF_OWNER, List.of(idempFallbackLockKey(idempKey)), token);
        } catch (Exception e) {
            log.debug("释放幂等回查锁跳过: key={}, err={}", idempKey, e.getMessage());
        }
    }

    /** 检查指定消息是否仍有尚未确认投递的待投递任务或投递死信（避免缓存回填把未发布消息标为已发布）。 */
    public boolean hasPendingOrDlqDelivery(Long messageId) {
        if (messageId == null) {
            return false;
        }
        String idStr = messageId.toString();
        try {
            if (Boolean.TRUE.equals(redis.opsForHash().hasKey(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, idStr))) {
                return true;
            }
            return Boolean.TRUE.equals(redis.opsForHash().hasKey(RedisKey.IM_PRIVATE_DELIVERY_DLQ, idStr));
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * P2-R02 兼容入口：转调严格三态暂存/DLQ 回查（供既有调用方或单测使用）。
     */
    public PrivateMessage findPendingByLocalId(Long sendId, Long recvId, String localId) {
        if (sendId == null || recvId == null || StrUtil.isBlank(localId)) {
            return null;
        }
        String convKey = Math.min(sendId, recvId) + "_" + Math.max(sendId, recvId);
        ExistingMessageLookupResult r = findPendingOrDlqByLocalIdStrict(convKey, sendId, recvId, localId, null);
        return r.status() == LookupStatus.FOUND ? r.message() : null;
    }

    /**
     * P4-FIX3-04(P2-02 & P2-03)：严格三态回查 Pending 与尚未解决的 DLQ 记录：
     * 1. O(1) 直查 PENDING_LOCAL_ID 身份索引；
     * 2. O(1) 直查 DLQ_LOCAL_ID 身份索引，并补扫未建索引的存量 DLQ；
     * 3. 若存在未建身份索引的存量 Pending，则按稳定 ID 游标有界分页扫描（突破原 500 条限制）；
     *    若扫描超过上限或 Redis 异常，返回 INDETERMINATE 禁止误判为不存在！
     */
    public ExistingMessageLookupResult findPendingOrDlqByLocalIdStrict(String convKey,
                                                                       Long sendId,
                                                                       Long recvId,
                                                                       String localId,
                                                                       Integer expectedType) {
        if (StrUtil.isBlank(convKey) || sendId == null || StrUtil.isBlank(localId)) {
            return ExistingMessageLookupResult.notFound();
        }
        String locField = localIdIndexField(convKey, sendId, localId);
        try {
            // 1. O(1) direct Pending localId index
            Object indexedIdObj = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, locField);
            if (indexedIdObj != null) {
                String idStr = indexedIdObj.toString();
                Object raw = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING, idStr);
                if (raw != null) {
                    ExistingMessageLookupResult parsed = parseStrictDirectMessage(
                            raw.toString(), idStr, convKey, sendId, recvId, localId, expectedType, "pending_index");
                    if (parsed.status() != LookupStatus.NOT_FOUND) {
                        return parsed;
                    }
                } else if (redis.opsForZSet().score(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, idStr) != null) {
                    return ExistingMessageLookupResult.indeterminate("pending_index_payload_missing");
                }
            }
            // 2. O(1) direct DLQ localId index + fallback scan for unindexed DLQ entries
            Object dlqIdObj = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID, locField);
            if (dlqIdObj != null) {
                String idStr = dlqIdObj.toString();
                Object raw = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_DLQ, idStr);
                if (raw == null) {
                    return ExistingMessageLookupResult.indeterminate("dlq_index_payload_missing");
                }
                return parseStrictDirectDlqMessage(raw.toString(), idStr, convKey, sendId, recvId, localId, expectedType);
            }
            Long dlqSize = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_DLQ);
            Long dlqIdxSize = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID);
            if (dlqSize != null && dlqSize > 0 && (dlqIdxSize == null || dlqIdxSize < dlqSize)) {
                if (dlqSize > (long) LEGACY_LOOKUP_PAGE_SIZE * LEGACY_LOOKUP_MAX_PAGES) {
                    return ExistingMessageLookupResult.indeterminate("dlq_unindexed_exceeds_scan_budget");
                }
                Map<Object, Object> dlqEntries = redis.opsForHash().entries(RedisKey.IM_PRIVATE_MESSAGE_DLQ);
                if (dlqEntries != null) {
                    for (Map.Entry<Object, Object> e : dlqEntries.entrySet()) {
                        if (e.getKey() == null || e.getValue() == null) {
                            return ExistingMessageLookupResult.indeterminate("dlq_scan_null_entry");
                        }
                        ExistingMessageLookupResult scanned = inspectScannedDlqMessage(
                                e.getValue().toString(), e.getKey().toString(), convKey, sendId, recvId, localId, expectedType);
                        if (scanned.status() != LookupStatus.NOT_FOUND) {
                            return scanned;
                        }
                    }
                }
            }
            // 3. Bounded stable-ID cursor scan when legacy unindexed Pending entries may exist
            Long pendingTotal = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
            Long pendingLocalIdx = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID);
            boolean needCursorScan = (pendingTotal != null && pendingTotal > 0)
                    && (pendingLocalIdx == null || pendingLocalIdx < pendingTotal || hasUnindexedLegacyPending());
            if (needCursorScan) {
                if (recvId != null) {
                    ExistingMessageLookupResult dirScan = scanZSetByStableCursor(
                            pendingDirKey(sendId, recvId), convKey, sendId, recvId, localId, expectedType);
                    if (dirScan.status() != LookupStatus.NOT_FOUND) {
                        return dirScan;
                    }
                }
                if (hasUnindexedLegacyPending()) {
                    ExistingMessageLookupResult globalScan = scanZSetByStableCursor(
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, convKey, sendId, recvId, localId, expectedType);
                    if (globalScan.status() != LookupStatus.NOT_FOUND) {
                        return globalScan;
                    }
                }
            }
            return ExistingMessageLookupResult.notFound();
        } catch (Exception e) {
            log.warn("Pending/DLQ 按 localId 严格回查异常: convKey={}, sendId={}, localId={}",
                    convKey, sendId, localId, e);
            return ExistingMessageLookupResult.indeterminate("redis_pending_lookup_error: " + e.getMessage());
        }
    }

    private ExistingMessageLookupResult scanZSetByStableCursor(String zsetKey,
                                                             String convKey,
                                                             Long sendId,
                                                             Long recvId,
                                                             String localId,
                                                             Integer expectedType) {
        String afterScore = "-inf";
        for (int page = 0; page < LEGACY_LOOKUP_MAX_PAGES; page++) {
            List<?> ids = redis.execute(ZRANGE_AFTER_SCORE, List.of(zsetKey),
                    afterScore, Integer.toString(LEGACY_LOOKUP_PAGE_SIZE));
            if (ids == null || ids.isEmpty()) {
                return ExistingMessageLookupResult.notFound();
            }
            List<Object> fields = new ArrayList<>(ids.size());
            String lastId = null;
            for (Object idObj : ids) {
                if (idObj != null) {
                    String idStr = idObj.toString();
                    fields.add(idStr);
                    lastId = idStr;
                }
            }
            List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, fields);
            if (payloads != null) {
                for (int i = 0; i < payloads.size() && i < fields.size(); i++) {
                    Object raw = payloads.get(i);
                    String idStr = fields.get(i).toString();
                    if (raw == null) {
                        if (redis.opsForZSet().score(zsetKey, idStr) != null) {
                            return ExistingMessageLookupResult.indeterminate("pending_scan_missing_payload:" + idStr);
                        }
                        continue;
                    }
                    ExistingMessageLookupResult scanned = inspectScannedPendingMessage(
                            raw.toString(), idStr, convKey, sendId, recvId, localId, expectedType);
                    if (scanned.status() != LookupStatus.NOT_FOUND) {
                        return scanned;
                    }
                }
            }
            if (ids.size() < LEGACY_LOOKUP_PAGE_SIZE) {
                return ExistingMessageLookupResult.notFound();
            }
            if (lastId == null) {
                return ExistingMessageLookupResult.indeterminate("invalid_cursor_id");
            }
            afterScore = "(" + lastId;
        }
        return ExistingMessageLookupResult.indeterminate("pending_cursor_scan_budget_exceeded");
    }

    private ExistingMessageLookupResult parseStrictDirectMessage(String rawJson,
                                                                 String idStr,
                                                                 String convKey,
                                                                 Long sendId,
                                                                 Long recvId,
                                                                 String localId,
                                                                 Integer expectedType,
                                                                 String source) {
        try {
            PrivateMessage m = JSON.parseObject(rawJson, PrivateMessage.class);
            if (m == null) {
                return ExistingMessageLookupResult.indeterminate(source + "_null_message");
            }
            if (m.getId() == null) {
                m.setId(parseLong(idStr));
            }
            String err = validateIdentityStrict(m, convKey, sendId, recvId, localId, expectedType);
            if (err != null) {
                return ExistingMessageLookupResult.indeterminate(source + "_" + err);
            }
            return ExistingMessageLookupResult.found(m, true);
        } catch (Exception e) {
            return ExistingMessageLookupResult.indeterminate(source + "_json_corrupt");
        }
    }

    private ExistingMessageLookupResult inspectScannedPendingMessage(String rawJson,
                                                                     String idStr,
                                                                     String convKey,
                                                                     Long sendId,
                                                                     Long recvId,
                                                                     String localId,
                                                                     Integer expectedType) {
        try {
            PrivateMessage m = JSON.parseObject(rawJson, PrivateMessage.class);
            if (m == null) {
                return ExistingMessageLookupResult.indeterminate("pending_scan_null_message:" + idStr);
            }
            if (m.getId() == null) {
                m.setId(parseLong(idStr));
            }
            if (!localId.equals(m.getLocalId())) {
                return ExistingMessageLookupResult.notFound();
            }
            if (m.getSendId() != null && !sendId.equals(m.getSendId())) {
                return ExistingMessageLookupResult.notFound();
            }
            if (StrUtil.isNotBlank(m.getConvKey()) && !convKey.equals(m.getConvKey())) {
                return ExistingMessageLookupResult.notFound();
            }
            String err = validateIdentityStrict(m, convKey, sendId, recvId, localId, expectedType);
            if (err != null) {
                return ExistingMessageLookupResult.indeterminate("pending_scan_" + err);
            }
            return ExistingMessageLookupResult.found(m, true);
        } catch (Exception e) {
            return ExistingMessageLookupResult.indeterminate("pending_scan_json_corrupt:" + idStr);
        }
    }

    private ExistingMessageLookupResult parseStrictDirectDlqMessage(String dlqRaw,
                                                                    String idStr,
                                                                    String convKey,
                                                                    Long sendId,
                                                                    Long recvId,
                                                                    String localId,
                                                                    Integer expectedType) {
        try {
            PrivateMessage m = decodeDlqMessage(dlqRaw, idStr);
            if (m == null) {
                return ExistingMessageLookupResult.indeterminate("dlq_index_null_message");
            }
            String err = validateIdentityStrict(m, convKey, sendId, recvId, localId, expectedType);
            if (err != null) {
                return ExistingMessageLookupResult.indeterminate("dlq_index_" + err);
            }
            return ExistingMessageLookupResult.found(m, true);
        } catch (Exception e) {
            return ExistingMessageLookupResult.indeterminate("dlq_index_json_corrupt");
        }
    }

    private ExistingMessageLookupResult inspectScannedDlqMessage(String dlqRaw,
                                                                 String idStr,
                                                                 String convKey,
                                                                 Long sendId,
                                                                 Long recvId,
                                                                 String localId,
                                                                 Integer expectedType) {
        try {
            PrivateMessage m = decodeDlqMessage(dlqRaw, idStr);
            if (m == null) {
                return ExistingMessageLookupResult.indeterminate("dlq_scan_null_message:" + idStr);
            }
            if (!localId.equals(m.getLocalId())) {
                return ExistingMessageLookupResult.notFound();
            }
            if (m.getSendId() != null && !sendId.equals(m.getSendId())) {
                return ExistingMessageLookupResult.notFound();
            }
            if (StrUtil.isNotBlank(m.getConvKey()) && !convKey.equals(m.getConvKey())) {
                return ExistingMessageLookupResult.notFound();
            }
            String err = validateIdentityStrict(m, convKey, sendId, recvId, localId, expectedType);
            if (err != null) {
                return ExistingMessageLookupResult.indeterminate("dlq_scan_" + err);
            }
            return ExistingMessageLookupResult.found(m, true);
        } catch (Exception e) {
            return ExistingMessageLookupResult.indeterminate("dlq_scan_json_corrupt:" + idStr);
        }
    }

    private PrivateMessage decodeDlqMessage(String dlqRaw, String idStr) {
        PoisonMessageRecord rec = JSON.parseObject(dlqRaw, PoisonMessageRecord.class);
        if (rec == null) {
            return null;
        }
        PrivateMessage m = rec.getMessage();
        if (m == null && StrUtil.isNotBlank(rec.getRawJson())) {
            m = JSON.parseObject(rec.getRawJson(), PrivateMessage.class);
        }
        if (m == null) {
            return null;
        }
        if (m.getId() == null) {
            m.setId(rec.getId() != null ? rec.getId() : parseLong(idStr));
        }
        if (m.getSeqNo() == null) {
            m.setSeqNo(rec.getSeqNo());
        }
        if (StrUtil.isBlank(m.getConvKey())) {
            m.setConvKey(rec.getConvKey());
        }
        return m;
    }

    /**
     * P4-FIX4-05 & P4-FIX5-05(P2-03)：统一严格核对通知 ID、正序号、会话键、发送者、接收者（及双方与 convKey 一致性）、类型与 localId，
     * 任何缺字段或冲突均返回具体错误原因（绝不放行、绝不写入零序号）。
     */
    static String validateIdentityStrict(PrivateMessage m,
                                         String convKey,
                                         Long sendId,
                                         String localId,
                                         Integer expectedType) {
        return validateIdentityStrict(m, convKey, sendId, null, localId, expectedType);
    }

    static String validateIdentityStrict(PrivateMessage m,
                                         String convKey,
                                         Long sendId,
                                         Long expectedRecvId,
                                         String localId,
                                         Integer expectedType) {
        if (m == null) {
            return "message_null";
        }
        if (m.getId() == null || m.getId() <= 0) {
            return "missing_id";
        }
        if (m.getSeqNo() == null || m.getSeqNo() <= 0) {
            return "missing_or_non_positive_seq_no";
        }
        if (StrUtil.isBlank(m.getConvKey()) || !convKey.equals(m.getConvKey())) {
            return "conv_key_missing_or_mismatch";
        }
        if (m.getSendId() == null || !sendId.equals(m.getSendId())) {
            return "send_id_missing_or_mismatch";
        }
        if (m.getRecvId() == null || m.getRecvId() <= 0) {
            return "recv_id_missing";
        }
        if (expectedRecvId != null && !expectedRecvId.equals(m.getRecvId())) {
            return "recv_id_mismatch";
        }
        String canonicalConvKey = Math.min(m.getSendId(), m.getRecvId()) + "_" + Math.max(m.getSendId(), m.getRecvId());
        if (!convKey.equals(canonicalConvKey)) {
            return "conv_participants_mismatch";
        }
        if (StrUtil.isBlank(m.getLocalId()) || !localId.equals(m.getLocalId())) {
            return "local_id_missing_or_mismatch";
        }
        if (expectedType != null && (m.getType() == null || !expectedType.equals(m.getType()))) {
            return "type_missing_or_mismatch";
        }
        return null;
    }

    static boolean matchesIdentity(PrivateMessage m,
                                   String convKey,
                                   Long sendId,
                                   String localId,
                                   Integer expectedType) {
        return validateIdentityStrict(m, convKey, sendId, localId, expectedType) == null;
    }

    /**
     * P1-R03 & P2-R02 兼容入口：转调严格三态归档回查。
     */
    public PrivateMessage findArchivedByLocalId(String convKey, Long sendId, String localId) {
        ExistingMessageLookupResult r = findArchivedByLocalIdStrict(convKey, sendId, localId, null);
        return r.status() == LookupStatus.FOUND ? r.message() : null;
    }

    /**
     * P4-FIX3-04(P2-03)：严格三态归档表回查。
     * 仅在 jdbc 为空或归档表确实不存在（MySQL 1146 / table doesn't exist）时视为 NOT_FOUND；
     * 任何连接异常、超时或其他数据库查询异常均返回 INDETERMINATE，禁止把查询失败当作未命中！
     */
    public ExistingMessageLookupResult findArchivedByLocalIdStrict(String convKey,
                                                                   Long sendId,
                                                                   String localId,
                                                                   Integer expectedType) {
        return findArchivedByLocalIdStrict(convKey, sendId, null, localId, expectedType);
    }

    public ExistingMessageLookupResult findArchivedByLocalIdStrict(String convKey,
                                                                   Long sendId,
                                                                   Long recvId,
                                                                   String localId,
                                                                   Integer expectedType) {
        if (jdbc == null || StrUtil.isBlank(convKey) || sendId == null || StrUtil.isBlank(localId)) {
            return ExistingMessageLookupResult.notFound();
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, seq_no, send_id, recv_id, conv_key, local_id, content, type, status, send_time " +
                            "FROM im_private_message_archive " +
                            "WHERE conv_key = ? AND send_id = ? AND local_id = ? ORDER BY id DESC LIMIT 1",
                    convKey, sendId, localId
            );
            if (rows == null || rows.isEmpty()) {
                return ExistingMessageLookupResult.notFound();
            }
            Map<String, Object> row = rows.get(0);
            PrivateMessage m = new PrivateMessage();
            Object idObj = row.get("id");
            Object seqObj = row.get("seq_no");
            if (idObj instanceof Number n) {
                m.setId(n.longValue());
            }
            if (seqObj instanceof Number n) {
                m.setSeqNo(n.longValue());
            }
            if (row.get("send_id") instanceof Number n) {
                m.setSendId(n.longValue());
            }
            if (row.get("recv_id") instanceof Number n) {
                m.setRecvId(n.longValue());
            }
            if (row.get("conv_key") != null) {
                m.setConvKey(row.get("conv_key").toString());
            }
            if (row.get("local_id") != null) {
                m.setLocalId(row.get("local_id").toString());
            }
            if (row.get("content") != null) {
                m.setContent(row.get("content").toString());
            }
            if (row.get("type") instanceof Number n) {
                m.setType(n.intValue());
            }
            if (row.get("status") instanceof Number n) {
                m.setStatus(n.intValue());
            }
            if (row.get("send_time") instanceof java.util.Date d) {
                m.setSendTime(d);
            }
            String err = validateIdentityStrict(m, convKey, sendId, recvId, localId, expectedType);
            if (err != null) {
                return ExistingMessageLookupResult.indeterminate("archive_" + err);
            }
            return ExistingMessageLookupResult.found(m, false);
        } catch (Exception e) {
            if (isArchiveTableMissing(e)) {
                log.debug("归档表 im_private_message_archive 不存在，视为无归档记录");
                return ExistingMessageLookupResult.notFound();
            }
            log.warn("回查归档表 localId 异常（保持不确定状态，禁止当作未命中）: convKey={}, localId={}, err={}",
                    convKey, localId, e.getMessage());
            return ExistingMessageLookupResult.indeterminate("archive_query_error: " + e.getMessage());
        }
    }

    private static boolean isArchiveTableMissing(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof java.sql.SQLException sqlEx && sqlEx.getErrorCode() == 1146) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && (msg.contains("doesn't exist") || msg.contains("Table \"IM_PRIVATE_MESSAGE_ARCHIVE\" not found"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** P1-05：查询会话在 DLQ 中未解决的最小缺口序号（无未解决毒消息返回 null）。 */
    public Long findMinDlqSeqNoForConv(String convKey) {
        if (StrUtil.isBlank(convKey)) {
            return null;
        }
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> first =
                redis.opsForZSet().rangeWithScores(dlqSeqKey(convKey), 0, 0);
        if (first == null || first.isEmpty()) {
            return null;
        }
        org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> tuple = first.iterator().next();
        if (tuple == null || tuple.getScore() == null) {
            return null;
        }
        return tuple.getScore().longValue();
    }

    /** P1-05：查询会话在 [startSeqNo, endSeqNo] 范围内所有未解决的 DLQ 缺口序号集合。 */
    public Set<Long> findDlqSeqNosInRange(String convKey, long startSeqNo, long endSeqNo) {
        if (StrUtil.isBlank(convKey) || startSeqNo > endSeqNo) {
            return Collections.emptySet();
        }
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().rangeByScoreWithScores(dlqSeqKey(convKey), startSeqNo, endSeqNo);
        if (tuples == null || tuples.isEmpty()) {
            return Collections.emptySet();
        }
        Set<Long> seqs = new LinkedHashSet<>(tuples.size());
        for (org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> tuple : tuples) {
            if (tuple != null && tuple.getScore() != null) {
                seqs.add(tuple.getScore().longValue());
            }
        }
        return seqs;
    }

    /**
     * P1-R01：有界查询会话在 [startSeqNo, endSeqNo] 范围内的首个未解决 DLQ 缺口序号（O(log N)，不枚举整个历史范围）。
     */
    public Long findFirstDlqSeqNoInRange(String convKey, long startSeqNo, long endSeqNo) {
        if (StrUtil.isBlank(convKey) || startSeqNo > endSeqNo) {
            return null;
        }
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().rangeByScoreWithScores(dlqSeqKey(convKey), startSeqNo, endSeqNo, 0, 1);
        if (tuples == null || tuples.isEmpty()) {
            return null;
        }
        org.springframework.data.redis.core.ZSetOperations.TypedTuple<String> first = tuples.iterator().next();
        if (first == null || first.getScore() == null) {
            return null;
        }
        long seq = first.getScore().longValue();
        return seq > 0 ? seq : null;
    }

    // 一次读取方向、DLQ 及完整性依据。未纳入原子索引的记录仍走保守核查。
    private static final DefaultRedisScript<Long> DIRECTION_BOUND = new DefaultRedisScript<>("""
            local n = redis.call('ZCARD', KEYS[1])
            if n > 0 then
              if n ~= tonumber(redis.call('HGET', KEYS[2], 'total') or '-1')
                 or n ~= redis.call('HLEN', KEYS[3])
                 or redis.call('HLEN', KEYS[4]) > 0
                 or redis.call('ZCARD', KEYS[5]) ~= tonumber(redis.call('HGET', KEYS[2], KEYS[5]) or '0')
                 or redis.call('HGET', KEYS[7], 'healthy') == '0' then return -1 end
            end
            local p = redis.call('ZRANGE', KEYS[5], 0, 0)[1]
            if p and not redis.call('ZSCORE', KEYS[1], p) then return -1 end
            local d = redis.call('ZRANGE', KEYS[6], 0, 0)[1]
            if not p then return tonumber(d) or 0 end
            if not d then return tonumber(p) end
            return math.min(tonumber(p), tonumber(d))
            """, Long.class);

    static Long verifiedDirectionMin(StringRedisTemplate redis, Long sender, Long receiver) {
        if (!globalPendingIndexHealthSnapshotTrusted) return null;
        Long result = redis.execute(DIRECTION_BOUND, List.of(
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, SCOPE_COUNTS,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                pendingDirKey(sender, receiver), dlqDirKey(sender, receiver),
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH));
        return result == null || result < 0 ? null : result;
    }

    private static final DefaultRedisScript<Long> CONVERSATION_PENDING = new DefaultRedisScript<>(
            "return redis.call('ZCARD', KEYS[1]) + redis.call('ZCARD', KEYS[2])", Long.class);

    public boolean hasPendingForConv(Long userId, Long friendId) {
        if (userId == null || friendId == null) return false;
        Long count = redis.execute(CONVERSATION_PENDING, List.of(
                pendingDirKey(userId, friendId), pendingDirKey(friendId, userId)));
        return count == null || count > 0;
    }

    /**
     * P1-R01 & P2-R04 & P4-FIX3-04(P2-04) & P4-FIX4-04(P2-01 & P2-02)：全局索引完整性核查结果。
     */
    public boolean hasUnindexedLegacyPending() {
        return findUnindexedLegacyPendingMinIdForDirection(redis, null, null, null) != null;
    }

    /**
     * P4-FIX4-04(P2-01 & P2-02)：按会话双向核查是否存在影响本会话的未核实 Pending 缺口。
     * 可定位到其他会话方向的缺口不阻塞无关会话；未知归属缺口保守阻塞所有会话。
     */
    public boolean hasUnindexedLegacyPendingForConv(Long userId, Long friendId) {
        if (userId == null || friendId == null) {
            return hasUnindexedLegacyPending();
        }
        Long forward = verifiedDirectionMin(redis, userId, friendId);
        Long reverse = userId.equals(friendId) ? forward : verifiedDirectionMin(redis, friendId, userId);
        if (forward != null && reverse != null) {
            return false;
        }
        if (findUnindexedLegacyPendingMinIdForDirection(redis, userId, friendId, null) != null) {
            return true;
        }
        if (!userId.equals(friendId)) {
            return findUnindexedLegacyPendingMinIdForDirection(redis, friendId, userId, null) != null;
        }
        return false;
    }

    /**
     * P4-FIX3-04(P2-04)：兼容入口，返回全局未验证/缺索引 Pending 的最小 ID（完整且无异常返回 null）。
     */
    static Long findUnindexedLegacyPendingMinId(StringRedisTemplate redis) {
        return findUnindexedLegacyPendingMinIdForDirection(redis, null, null, null);
    }

    /**
     * P4-FIX4-04 & P4-FIX5-03 & P4-FIX5-04：返回影响指定方向 (sendId -> recvId) 的未验证/缺索引 Pending 最小 ID：
     * - 复用 03 的高水位核查进度（已发布快照或进行中已核实游标），未核实部分保守限制推进；
     * - 区间推进统一基于权威 PENDING_IDS 分段有界 Lua 核查（每页 1 次 Redis RTT），防止绕过版本的等量 META 替换漏检；
     * - 单次预算不足时仅推进至连续核实边界；已知归属方向缺口仅拦截对应方向且不删全局快照，未知归属从最早缺口保守拦截。
     */
    static Long findUnindexedLegacyPendingMinIdForDirection(StringRedisTemplate redis,
                                                            Long sendId,
                                                            Long recvId,
                                                            Long targetUpperBound) {
        Long pendingCount = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
        if (pendingCount == null || pendingCount <= 0) {
            return null;
        }
        boolean snapshotTrusted = globalPendingIndexHealthSnapshotTrusted;
        Map<Object, Object> health = snapshotTrusted
                ? redis.opsForHash().entries(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH) : null;
        boolean hasSnapshot = snapshotTrusted && health != null && !health.isEmpty();
        Map<Object, Object> verifyState = !hasSnapshot && snapshotTrusted
                ? redis.opsForHash().entries(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE) : null;
        Long partialVerifiedCursor = (verifyState != null && !verifyState.isEmpty())
                ? parseLongStaticObj(verifyState.get("cursor")) : null;

        // 大批量 (>2000) 且快照可信模式下既无快照也无后台进度：保守阻塞直至后台有界核查产生可复用进度
        if (snapshotTrusted && !hasSnapshot
                && (partialVerifiedCursor == null || partialVerifiedCursor <= 0)
                && pendingCount > INLINE_INTEGRITY_CHECK_MAX_PENDING) {
            return findFirstZSetIdStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
        }

        // 若仅有进行中的后台部分进度（尚无快照），仅允许复用已核实前缀 (0, partialVerifiedCursor]，超界由首个未核实 ID 拦截
        Long effectiveUpper = targetUpperBound;
        Long unverifiedTailId = null;
        if (snapshotTrusted && !hasSnapshot && partialVerifiedCursor != null && partialVerifiedCursor > 0
                && pendingCount > INLINE_INTEGRITY_CHECK_MAX_PENDING) {
            if (effectiveUpper == null || effectiveUpper > partialVerifiedCursor) {
                effectiveUpper = partialVerifiedCursor;
                unverifiedTailId = findFirstZSetIdAfterStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        partialVerifiedCursor, targetUpperBound);
            }
        }

        String before = getIndexVersion(redis);
        Long rangeGap = verifyRangeBoundedForDirection(
                redis, sendId, recvId, effectiveUpper,
                inlineVerifyMaxPages, BACKGROUND_HEALTH_CHECK_PAGE_SIZE);
        if (!before.equals(getIndexVersion(redis))) {
            return minNonNull(rangeGap, findFirstZSetIdStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS));
        }
        return minNonNull(rangeGap, unverifiedTailId);
    }

    /**
     * P4-FIX5-04(P2-02)：从权威 PENDING_IDS 按有界分页 Lua（每页 1 次 Redis RTT）核查 (0, upperBound] 成员与方向完整性；
     * 前台只读取核查结果，不发布快照或修复方向索引。
     * 预算不足时返回连续核实边界后的首个未核实 ID，禁止越过未核实区间。
     */
    private static Long verifyRangeBoundedForDirection(StringRedisTemplate redis,
                                                       Long sendId,
                                                       Long recvId,
                                                       Long upperBound,
                                                       int maxPages,
                                                       int pageSize) {
        String targetDirFilter = (sendId != null && recvId != null)
                ? (sendId + ":" + recvId) : "__GLOBAL__";
        String maxScore = (upperBound != null && upperBound > 0) ? upperBound.toString() : "+inf";
        String afterScore = "-inf";
        String lastVerifiedId = null;

        for (int page = 0; page < Math.max(1, maxPages); page++) {
            verifyRangeLuaCallCounter.incrementAndGet();
            List<?> res = redis.execute(
                    VERIFY_PENDING_RANGE_PAGE,
                    List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES),
                    afterScore, maxScore, Integer.toString(pageSize),
                    RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR, targetDirFilter
            );
            if (res == null || res.size() < 8) {
                return findFirstZSetIdStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
            }
            int scanned = (int) parseLongStatic(res.get(0), 0L);
            String pageLastId = res.get(1) == null ? "" : res.get(1).toString();
            boolean reachedEnd = "1".equals(String.valueOf(res.get(2)));
            Long unknownMin = parseLongStaticObj(res.get(3));
            Long matchingDirGap = parseLongStaticObj(res.get(4));

            if (unknownMin != null) {
                return unknownMin;
            }
            if (matchingDirGap != null) {
                // 已知归属的方向缺口仅限制本方向，不删除全局健康快照以免误伤无关会话
                return matchingDirGap;
            }
            if (scanned == 0 || reachedEnd) {
                return null;
            }
            if (StrUtil.isBlank(pageLastId)) {
                return findFirstZSetIdStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
            }
            lastVerifiedId = pageLastId;
            afterScore = "(" + lastVerifiedId;
        }
        // 单次预算耗尽：仅推进至连续核实边界 lastVerifiedId，若之后仍有 Pending ID 则返回其最小 ID 保守截断
        if (StrUtil.isNotBlank(lastVerifiedId)) {
            Long lastNum = parseLongStaticObj(lastVerifiedId);
            if (lastNum != null) {
                return findFirstZSetIdAfterStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, lastNum, upperBound);
            }
        }
        return findFirstZSetIdStatic(redis, RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
    }

    /**
     * P4-FIX3-04(P2-04) & P4-FIX4-04 & P4-FIX5-04：使用每页 1 RTT 的有界 Lua 整轮核对 PENDING_IDS、META 与方向索引，
     * 核查前后索引版本一致且快照开关启用时原子发布共享健康快照与按方向缺口表。
     */
    public PendingIndexHealth verifyPendingIndexIntegrity() {
        return verifyPendingIndexIntegrity(redis);
    }

    static PendingIndexHealth verifyPendingIndexIntegrity(StringRedisTemplate redis) {
        String versionBefore = getIndexVersion(redis);
        Long pendingCountObj = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
        long pendingCount = pendingCountObj == null ? 0L : pendingCountObj;
        if (pendingCount <= 0) {
            boolean published = globalPendingIndexHealthSnapshotTrusted
                    && publishPendingIndexHealthIfVersionMatches(redis, versionBefore, "0", true,
                    null, null, 0, 0, 0, 0, 0L, Map.of());
            return new PendingIndexHealth(true, null, null, 0, 0, 0, 0, Map.of(), versionBefore, published);
        }
        int missingMeta = 0;
        int missingDir = 0;
        int activeAnomalies = 0;
        Long minUnindexed = null;
        Long unknownMinUnindexed = null;
        Map<String, Long> dirGaps = new LinkedHashMap<>();
        String afterScore = "-inf";
        String lastId = "0";
        long scannedTotal = 0L;
        while (true) {
            verifyRangeLuaCallCounter.incrementAndGet();
            List<?> res = redis.execute(
                    VERIFY_PENDING_RANGE_PAGE,
                    List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES),
                    afterScore, "+inf", Integer.toString(BACKGROUND_HEALTH_CHECK_PAGE_SIZE),
                    RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR, ""
            );
            if (res == null || res.size() < 8) {
                break;
            }
            int scanned = (int) parseLongStatic(res.get(0), 0L);
            String pageLast = res.get(1) == null ? "" : res.get(1).toString();
            boolean reachedEnd = "1".equals(String.valueOf(res.get(2)));
            missingMeta += (int) parseLongStatic(res.get(5), 0L);
            missingDir += (int) parseLongStatic(res.get(6), 0L);
            activeAnomalies += (int) parseLongStatic(res.get(7), 0L);
            scannedTotal += scanned;
            for (int i = 8; i + 1 < res.size(); i += 2) {
                Long badId = parseLongStaticObj(res.get(i));
                String kind = res.get(i + 1) == null ? "" : res.get(i + 1).toString();
                if (badId == null) {
                    continue;
                }
                minUnindexed = minNonNull(minUnindexed, badId);
                if ("U".equals(kind)) {
                    unknownMinUnindexed = minNonNull(unknownMinUnindexed, badId);
                } else if (kind.startsWith("D:")) {
                    dirGaps.merge(kind.substring(2), badId, Math::min);
                }
            }
            if (StrUtil.isNotBlank(pageLast)) {
                lastId = pageLast;
            }
            if (scanned == 0 || reachedEnd || StrUtil.isBlank(pageLast)) {
                break;
            }
            afterScore = "(" + pageLast;
        }
        Long metaSize = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META);
        long metaCnt = metaSize == null ? 0L : metaSize;
        int staleMeta = (int) Math.max(0L, metaCnt - Math.max(0L, scannedTotal - missingMeta));
        boolean healthy = (missingMeta == 0 && missingDir == 0 && activeAnomalies == 0);
        boolean published = globalPendingIndexHealthSnapshotTrusted
                && publishPendingIndexHealthIfVersionMatches(redis, versionBefore, lastId, healthy,
                minUnindexed, unknownMinUnindexed, missingMeta, missingDir, staleMeta,
                activeAnomalies, scannedTotal, dirGaps);
        return new PendingIndexHealth(
                healthy, minUnindexed, unknownMinUnindexed,
                missingMeta, missingDir, staleMeta, activeAnomalies,
                dirGaps, versionBefore, published);
    }

    /**
     * P4-FIX4-04 & P4-FIX5-03：后台周期有界回填与高水位健康核查调度入口。
     * 每轮固定最大 ID，持久化上界/游标/脏集进度，多实例互斥按令牌校验与释放，持续写入下稳定推进并完成发布。
     */
    @Scheduled(fixedDelayString = "${im.private.pending-index-check-interval-ms:5000}")
    public void scheduledBackfillAndVerifyPendingIndexes() {
        try {
            runBoundedPendingIndexCheck(BACKGROUND_HEALTH_CHECK_PAGE_SIZE);
        } catch (Exception e) {
            log.warn("后台 Pending 索引有界核查异常", e);
        }
    }

    /**
     * P4-FIX4-04 & P4-FIX5-03：单步有界后台回填 + 高水位可续跑完整性核查（多实例互斥且按令牌校验所有权）。
     */
    public BoundedHealthCheckResult runBoundedPendingIndexCheck(int pageSize) {
        return runBoundedPendingIndexCheck(pageSize, null, null);
    }

    /** 供测试注入锁过期接管与发布前并发变更窗口的包内入口。 */
    BoundedHealthCheckResult runBoundedPendingIndexCheck(int pageSize,
                                                         Runnable beforeCommitHook,
                                                         Runnable beforePublishHook) {
        if (pageSize <= 0) {
            return new BoundedHealthCheckResult(false, 0, 0, false, false);
        }
        String lockToken = java.util.UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(
                RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                lockToken,
                HEALTH_CHECK_LOCK_TTL_MS,
                TimeUnit.MILLISECONDS);
        if (!Boolean.TRUE.equals(acquired)) {
            return new BoundedHealthCheckResult(false, 0, 0, false, false);
        }
        try {
            int backfilled = 0;
            Long pendingCount = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS);
            Long metaCount = redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META);
            String backfillCursor = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR);
            if ((pendingCount != null && pendingCount > 0)
                    && (StrUtil.isNotBlank(backfillCursor) || metaCount == null || metaCount < pendingCount)) {
                LegacyPendingBackfillReport bf = backfillLegacyPendingIndexesPageOnly(pageSize);
                backfilled = bf.backfilled();
            }
            return verifyPendingIndexIntegrityStepInternal(
                    pageSize, backfilled, lockToken, beforeCommitHook, beforePublishHook);
        } finally {
            try {
                redis.execute(RELEASE_LOCK_IF_OWNER,
                        List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK),
                        lockToken);
            } catch (Exception e) {
                log.debug("释放 Pending 健康核查锁跳过: {}", e.getMessage());
            }
        }
    }

    /**
     * P4-FIX5-03 高水位可断点续跑分页核查：
     * 1. 首步固定 watermarkMaxId 与单调 roundEpoch；高位新增原子维护索引不重置游标；
     * 2. 每页 1 次有界 Lua 核查 (cursor, watermarkMaxId]，提交进度前原子校验锁所有权与 roundEpoch；
     * 3. 扫至上界后分页复核 VERIFY_DIRTY（已扫描区间的补写/刷盘/隔离/回放），发布前原子核对锁所有权、进度与 dirtySeq。
     */
    private BoundedHealthCheckResult verifyPendingIndexIntegrityStepInternal(int pageSize,
                                                                             int backfilled,
                                                                             String lockToken,
                                                                             Runnable beforeCommitHook,
                                                                             Runnable beforePublishHook) {
        List<?> roundInit = redis.execute(
                INIT_OR_LOAD_VERIFY_ROUND,
                List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_EPOCH,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING),
                lockToken
        );
        if (roundInit == null || roundInit.isEmpty() || !"OK".equals(String.valueOf(roundInit.get(0)))) {
            return new BoundedHealthCheckResult(true, backfilled, 0, false, false);
        }
        String roundEpoch = String.valueOf(roundInit.get(1));
        String watermarkStr = String.valueOf(roundInit.get(2));
        String cursor = roundInit.get(3) == null ? "" : roundInit.get(3).toString();
        boolean mainDone = "1".equals(String.valueOf(roundInit.get(4)));
        long watermarkNum = parseLongStatic(watermarkStr, 0L);

        if (watermarkNum <= 0L) {
            if (beforePublishHook != null) {
                beforePublishHook.run();
            }
            Long committed = redis.execute(
                    COMMIT_VERIFY_PROGRESS_IF_OWNER,
                    List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING),
                    lockToken, roundEpoch, "", "1", "0"
            );
            if (committed == null || committed <= 0) {
                return new BoundedHealthCheckResult(true, backfilled, 0, false, false);
            }
            String dirtySeq = getVerifyDirtySeq(redis);
            Long pub = redis.execute(
                    PUBLISH_VERIFY_ROUND_IF_OWNER,
                    List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_META),
                    lockToken, roundEpoch, dirtySeq, Long.toString(PENDING_INDEX_HEALTH_TTL_SECONDS),
                    Long.toString(System.currentTimeMillis()),
                    globalPendingIndexHealthSnapshotTrusted ? "1" : "0"
            );
            boolean ok = pub != null && pub > 0;
            return new BoundedHealthCheckResult(true, backfilled, 0, ok, ok && globalPendingIndexHealthSnapshotTrusted);
        }

        int verifiedInStep = 0;
        if (!mainDone) {
            String afterScore = StrUtil.isNotBlank(cursor) ? ("(" + cursor.trim()) : "-inf";
            verifyRangeLuaCallCounter.incrementAndGet();
            List<?> pageRes = redis.execute(
                    VERIFY_PENDING_RANGE_PAGE,
                    List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                            RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK, SCOPE_COUNTS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING),
                    afterScore, watermarkStr, Integer.toString(pageSize),
                    RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR, "", lockToken
            );
            if (pageRes == null || pageRes.size() < 8) {
                return new BoundedHealthCheckResult(true, backfilled, 0, false, false);
            }
            verifiedInStep = (int) parseLongStatic(pageRes.get(0), 0L);
            String pageLastId = pageRes.get(1) == null ? "" : pageRes.get(1).toString();
            boolean reachedEnd = "1".equals(String.valueOf(pageRes.get(2)));
            if (!reachedEnd && StrUtil.isNotBlank(pageLastId)) {
                Long lastNum = parseLongStaticObj(pageLastId);
                if (lastNum != null && lastNum >= watermarkNum) {
                    reachedEnd = true;
                }
            }
            if (beforeCommitHook != null) {
                beforeCommitHook.run();
            }
            List<String> commitArgs = new ArrayList<>(5 + Math.max(0, pageRes.size() - 8));
            commitArgs.add(lockToken);
            commitArgs.add(roundEpoch);
            commitArgs.add(pageLastId);
            commitArgs.add(reachedEnd ? "1" : "0");
            commitArgs.add(Integer.toString(verifiedInStep));
            for (int i = 8; i + 1 < pageRes.size(); i += 2) {
                commitArgs.add(pageRes.get(i) == null ? "" : pageRes.get(i).toString());
                commitArgs.add(pageRes.get(i + 1) == null ? "" : pageRes.get(i + 1).toString());
            }
            Long committed = redis.execute(
                    COMMIT_VERIFY_PROGRESS_IF_OWNER,
                    List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING),
                    commitArgs.toArray()
            );
            if (committed == null || committed <= 0) {
                return new BoundedHealthCheckResult(true, backfilled, verifiedInStep, false, false);
            }
            if (!reachedEnd) {
                return new BoundedHealthCheckResult(true, backfilled, verifiedInStep, false, false);
            }
        }

        // 主扫描到达上界后：分页复核已扫描区间的受影响脏 ID（补写/刷盘/隔离/回放），再原子核对发布
        Long dirtyCount = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY);
        if (dirtyCount != null && dirtyCount > 0) {
            Long remainingDirty = redis.execute(
                    RECHECK_DIRTY_IDS_IF_OWNER,
                    List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                            RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING),
                    lockToken, roundEpoch, Integer.toString(pageSize),
                    RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR
            );
            if (remainingDirty == null || remainingDirty < 0 || remainingDirty > 0) {
                return new BoundedHealthCheckResult(true, backfilled, verifiedInStep, false, false);
            }
        }

        String dirtySeqBeforePublish = getVerifyDirtySeq(redis);
        if (beforePublishHook != null) {
            beforePublishHook.run();
        }
        Long publishedOk = redis.execute(
                PUBLISH_VERIFY_ROUND_IF_OWNER,
                List.of(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META),
                lockToken, roundEpoch, dirtySeqBeforePublish,
                Long.toString(PENDING_INDEX_HEALTH_TTL_SECONDS),
                Long.toString(System.currentTimeMillis()),
                globalPendingIndexHealthSnapshotTrusted ? "1" : "0"
        );
        boolean completed = publishedOk != null && publishedOk > 0;
        return new BoundedHealthCheckResult(
                true, backfilled, verifiedInStep, completed, completed && globalPendingIndexHealthSnapshotTrusted);
    }

    static void markVerifyDirtyIfInRange(StringRedisTemplate redis, Long msgId) {
        if (redis == null || msgId == null || redis.opsForHash() == null) {
            return;
        }
        try {
            Object wmRaw = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "watermarkMaxId");
            Long wm = parseLongStaticObj(wmRaw);
            if (wm != null && msgId <= wm) {
                redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY, msgId.toString(), msgId);
                if (redis.opsForValue() != null) {
                    redis.opsForValue().increment(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String getVerifyDirtySeq(StringRedisTemplate redis) {
        if (redis == null || redis.opsForValue() == null) {
            return "0";
        }
        String v = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ);
        return StrUtil.isBlank(v) ? "0" : v.trim();
    }

    private static Long findFirstZSetIdAfterStatic(StringRedisTemplate redis,
                                                   String zsetKey,
                                                   long afterExclusive,
                                                   Long maxInclusive) {
        String maxStr = (maxInclusive != null && maxInclusive > 0) ? maxInclusive.toString() : "+inf";
        List<?> next = redis.execute(
                ZRANGE_AFTER_SCORE_BOUNDED,
                List.of(zsetKey),
                "(" + afterExclusive, maxStr, "1"
        );
        if (next == null || next.isEmpty()) {
            return null;
        }
        return parseLongStaticObj(next.get(0));
    }

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ZRANGE_AFTER_SCORE_BOUNDED = new DefaultRedisScript<>(
            "return redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[1], ARGV[2], 'LIMIT', 0, tonumber(ARGV[3]))",
            List.class);

    private static boolean publishPendingIndexHealthIfVersionMatches(StringRedisTemplate redis,
                                                                     String expectedVersion,
                                                                     String verifiedMaxId,
                                                                     boolean healthy,
                                                                     Long minUnindexedId,
                                                                     Long unknownMinUnindexedId,
                                                                     int missingMetaCount,
                                                                     int missingDirCount,
                                                                     int staleMetaCount,
                                                                     int anomalyCount,
                                                                     long pendingCount,
                                                                     Map<String, Long> dirGaps) {
        List<String> args = new ArrayList<>(12 + (dirGaps == null ? 0 : dirGaps.size() * 2));
        args.add(expectedVersion == null ? "0" : expectedVersion);
        args.add(Long.toString(PENDING_INDEX_HEALTH_TTL_SECONDS));
        args.add(healthy ? "1" : "0");
        args.add(minUnindexedId == null ? "" : minUnindexedId.toString());
        args.add(unknownMinUnindexedId == null ? "" : unknownMinUnindexedId.toString());
        args.add(Integer.toString(missingMetaCount));
        args.add(Integer.toString(missingDirCount));
        args.add(Integer.toString(staleMetaCount));
        args.add(Integer.toString(anomalyCount));
        args.add(Long.toString(pendingCount));
        args.add(Long.toString(System.currentTimeMillis()));
        args.add(verifiedMaxId == null ? "0" : verifiedMaxId);
        if (dirGaps != null) {
            for (Map.Entry<String, Long> e : dirGaps.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    args.add(e.getKey());
                    args.add(e.getValue().toString());
                }
            }
        }
        Long ok = redis.execute(
                PUBLISH_PENDING_INDEX_HEALTH_IF_VERSION_MATCHES,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS),
                args.toArray()
        );
        return ok != null && ok > 0;
    }

    static String getIndexVersion(StringRedisTemplate redis) {
        if (redis == null || redis.opsForValue() == null) {
            return "0";
        }
        String v = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION);
        return StrUtil.isBlank(v) ? "0" : v.trim();
    }

    private static Long minNonNull(Long a, Long b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }

    private static Long findFirstZSetIdStatic(StringRedisTemplate redis, String zsetKey) {
        Set<String> ids = redis.opsForZSet().range(zsetKey, 0, 0);
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        return parseLongStaticObj(ids.iterator().next());
    }

    private static long parseLongStatic(Object raw, long defaultVal) {
        Long v = parseLongStaticObj(raw);
        return v == null ? defaultVal : v;
    }

    private static Long parseLongStaticObj(Object raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public record LegacyPendingBackfillReport(int scanned, int backfilled, int unrecoverable) {
    }

    /** 仅执行单页回填（不触发同步全量 verify，供后台有界核查分步调用）。 */
    private LegacyPendingBackfillReport backfillLegacyPendingIndexesPageOnly(int limit) {
        return backfillLegacyPendingIndexesInternal(limit, false);
    }

    /**
     * P2-R04 & P4-FIX3-04(P2-04) 滚动升级存量兼容：
     * - 按稳定 ID 游标（{@code IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR}）分页扫描，支持跨进程断点续跑，
     *   即使首页记录长期保留也不会阻塞后续页；
     * - 写回采用 {@code BACKFILL_PENDING_INDEX_CAS} 原子校验原始载荷仍存在且未变化，杜绝并发刷盘后重建残留索引；
     * - 损坏记录留存原始载荷并单独登记至 {@code IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES}，不中断后续页；
     * - 整页处理成功后才推进游标；整轮结束后核对 ID/META/方向索引差集并刷新共享健康快照。
     */
    public LegacyPendingBackfillReport backfillLegacyPendingIndexes(int limit) {
        return backfillLegacyPendingIndexesInternal(limit, true);
    }

    private LegacyPendingBackfillReport backfillLegacyPendingIndexesInternal(int limit, boolean verifyOnComplete) {
        if (limit <= 0) {
            return new LegacyPendingBackfillReport(0, 0, 0);
        }
        String savedCursor = redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR);
        String afterScore = StrUtil.isNotBlank(savedCursor) ? ("(" + savedCursor.trim()) : "-inf";
        List<?> idPage = redis.execute(ZRANGE_AFTER_SCORE,
                List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS),
                afterScore, Integer.toString(limit));
        if (idPage == null || idPage.isEmpty()) {
            redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR);
            if (verifyOnComplete) {
                verifyPendingIndexIntegrity();
            }
            return new LegacyPendingBackfillReport(0, 0, 0);
        }
        List<Object> idList = new ArrayList<>(idPage.size());
        String lastIdInPage = null;
        for (Object o : idPage) {
            if (o != null) {
                String s = o.toString();
                idList.add(s);
                lastIdInPage = s;
            }
        }
        List<Object> payloads = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING, idList);
        List<Object> metas = redis.opsForHash().multiGet(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, idList);
        int backfilled = 0;
        int unrecoverable = 0;
        for (int i = 0; i < idList.size(); i++) {
            String idStr = idList.get(i).toString();
            Object raw = (payloads != null && i < payloads.size()) ? payloads.get(i) : null;
            Long id = parseLong(idStr);
            if (raw == null || id == null) {
                // 若在批量读期间已被并发刷盘移除 PENDING_IDS，不算异常
                if (redis.opsForZSet().score(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, idStr) != null) {
                    unrecoverable++;
                    redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                            idStr, "missing_payload");
                    log.warn("旧版 Pending 记录缺少原始载荷，保留待核查: id={}", idStr);
                }
                continue;
            }
            String rawStr = raw.toString();
            try {
                PrivateMessage m = JSON.parseObject(rawStr, PrivateMessage.class);
                if (m == null || m.getSendId() == null || m.getRecvId() == null) {
                    unrecoverable++;
                    redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                            idStr, "missing_direction_fields");
                    log.warn("旧版 Pending 记录缺少方向字段，保留待核查: id={}", idStr);
                    continue;
                }
                String convKey = StrUtil.isNotBlank(m.getConvKey())
                        ? m.getConvKey()
                        : (Math.min(m.getSendId(), m.getRecvId()) + "_" + Math.max(m.getSendId(), m.getRecvId()));
                long seqNo = m.getSeqNo() != null ? m.getSeqNo() : 0L;
                String metaValue = buildPendingMetaPrefix(m.getSendId(), m.getRecvId(), convKey) + "|" + seqNo;
                String dirKey = pendingDirKey(m.getSendId(), m.getRecvId());
                String localIdField = localIdIndexField(convKey, m.getSendId(), m.getLocalId());
                Object existingMeta = (metas != null && i < metas.size()) ? metas.get(i) : null;
                boolean alreadyHasMeta = metaValue.equals(existingMeta);
                boolean alreadyHasDir = alreadyHasMeta && redis.opsForZSet().score(dirKey, idStr) != null;
                boolean alreadyHasLocal = StrUtil.isBlank(localIdField)
                        || idStr.equals(redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, localIdField));
                if (alreadyHasMeta && alreadyHasDir && alreadyHasLocal) {
                    redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES, idStr);
                    continue;
                }
                Long casOk = redis.execute(
                        BACKFILL_PENDING_INDEX_CAS,
                        List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                                dirKey,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                                RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ),
                        idStr, rawStr, metaValue, idStr, localIdField
                );
                if (casOk != null && casOk > 0) {
                    backfilled++;
                }
            } catch (Exception e) {
                unrecoverable++;
                redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES,
                        idStr, "deserialize_error:" + StrUtil.sub(StrUtil.nullToEmpty(e.getMessage()), 0, 120));
                log.warn("旧版 Pending 记录反序列化失败，保留原始载荷待核查: id={}, err={}", idStr, e.getMessage());
            }
        }
        // 整页处理成功后推进跨进程游标；若本页未满说明已到达队尾，执行整轮集合差集核对并清理游标
        if (idList.size() >= limit && lastIdInPage != null) {
            redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR, lastIdInPage);
        } else {
            redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR);
            if (verifyOnComplete) {
                verifyPendingIndexIntegrity();
            }
        }
        return new LegacyPendingBackfillReport(idList.size(), backfilled, unrecoverable);
    }

    public Long findMinPendingIdForDirection(Long sendId, Long recvId) {
        return findFirstZSetId(pendingDirKey(sendId, recvId));
    }

    public Long findMinDlqIdForDirection(Long sendId, Long recvId) {
        return findFirstZSetId(dlqDirKey(sendId, recvId));
    }

    private Long findFirstZSetId(String zsetKey) {
        Set<String> ids = redis.opsForZSet().range(zsetKey, 0, 0);
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        return parseLong(ids.iterator().next());
    }

    private void sleepQuietly(int ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * P2-05：独立采样 MySQL InnoDB 行锁等待次数与累计耗时增量（与 Redisson 分布式锁等待指标解耦）。
     */
    @Scheduled(fixedDelay = 5000)
    public void sampleMysqlRowLockStats() {
        if (observabilityMetrics == null || jdbc == null) {
            return;
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits', 'Innodb_row_lock_time')");
            if (rows == null || rows.isEmpty()) {
                return;
            }
            Long waits = null;
            Long timeMs = null;
            for (Map<String, Object> row : rows) {
                Object nameObj = row.get("Variable_name");
                Object valObj = row.get("Value");
                if (nameObj == null || valObj == null) {
                    continue;
                }
                String name = nameObj.toString();
                Long parsed = parseLong(valObj.toString());
                if (parsed == null) {
                    continue;
                }
                if ("Innodb_row_lock_waits".equalsIgnoreCase(name)) {
                    waits = parsed;
                } else if ("Innodb_row_lock_time".equalsIgnoreCase(name)) {
                    timeMs = parsed;
                }
            }
            long waitsDelta = 0L;
            long timeDelta = 0L;
            if (waits != null) {
                long prev = lastMysqlRowLockWaits.getAndSet(waits);
                if (prev >= 0 && waits > prev) {
                    waitsDelta = waits - prev;
                }
            }
            if (timeMs != null) {
                long prev = lastMysqlRowLockTimeMs.getAndSet(timeMs);
                if (prev >= 0 && timeMs > prev) {
                    timeDelta = timeMs - prev;
                }
            }
            if (waitsDelta > 0 || timeDelta > 0) {
                observabilityMetrics.recordPrivateMysqlRowLockDelta(waitsDelta, timeDelta);
            }
        } catch (Exception e) {
            log.debug("采样 MySQL InnoDB 行锁指标跳过: {}", e.getMessage());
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
        long sqlStart = System.nanoTime();
        boolean ok = false;
        try {
            jdbc.update(sql, args.toArray());
            ok = true;
        } finally {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateMysqlBatchInsert(System.nanoTime() - sqlStart, ok);
            }
        }
    }
}
