package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.vo.PrivateMessageVO;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * P4-04 / P4-06 / P4-07 私聊统一待投递任务与多实例租约补偿服务：
 * <ul>
 *     <li>待投递任务由 Redis Lua 在发号暂存时原子写入独立载荷表 {@code IM_PRIVATE_DELIVERY_PAYLOAD}，
 *         生命周期与待落库暂存完全独立，批量落库完成后绝不删除补偿载荷；</li>
 *     <li>所有完成、续租、重排与转死信脚本均严格校验：任务存在、令牌匹配且租约未过期，杜绝过期 Worker 复活或误删任务；</li>
 *     <li>仅在 Kafka Broker 确认全部目标成功后才清理待投递任务并将幂等记录置为已发布；
 *         重试耗尽或载荷损坏时原子转入可重放投递死信 {@code IM_PRIVATE_DELIVERY_DLQ}，绝不按成功清理；</li>
 *     <li>撤回消息原子取消原待投递/死信任务并写入撤回标记，发送前复核最新撤回状态，防止撤回后正文再推送或离线预览；</li>
 *     <li>通过独立创建时间有序集合 {@code IM_PRIVATE_DELIVERY_CREATED} 精确度量最老待投递任务年龄。</li>
 * </ul>
 */
@Slf4j
@Component
public class PrivateDeliveryCompensationService {

    private static final int DEFAULT_CLAIM_BATCH = 10;
    private static final long BASE_BACKOFF_MS = 1000L;
    private static final long MAX_BACKOFF_MS = 30_000L;
    private static final long RECALL_MARK_TTL_SECONDS = 7L * 24 * 3600;

    /**
     * 多实例原子抢占到期（或租约已超时）的待投递任务：
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=CREATED_ZSET
     * ARGV[1]=nowMs, ARGV[2]=batchSize, ARGV[3]=newLeaseUntilMs, ARGV[4]=claimToken, ARGV[5]=instanceId
     * 返回扁平列表：[taskId1, payloadJson1, reclaimedFlag1, ...]
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_DUE_TASKS = new DefaultRedisScript<>(
            "local due = redis.call('ZRANGEBYSCORE', KEYS[2], '-inf', ARGV[1], 'LIMIT', 0, tonumber(ARGV[2])); " +
                    "local now = tonumber(ARGV[1]); " +
                    "local leaseVal = ARGV[4] .. '|' .. ARGV[3] .. '|' .. ARGV[5]; " +
                    "local res = {}; " +
                    "for i = 1, #due do " +
                    "  local id = due[i]; " +
                    "  local payload = redis.call('HGET', KEYS[1], id); " +
                    "  if not payload then " +
                    "    redis.call('ZREM', KEYS[2], id); " +
                    "    redis.call('HDEL', KEYS[3], id); " +
                    "    redis.call('ZREM', KEYS[4], id); " +
                    "  else " +
                    "    local curLease = redis.call('HGET', KEYS[3], id); " +
                    "    local canClaim = true; " +
                    "    local reclaimed = '0'; " +
                    "    if curLease then " +
                    "      local p1 = string.find(curLease, '|'); " +
                    "      if p1 then " +
                    "        local p2 = string.find(curLease, '|', p1 + 1); " +
                    "        local leaseUntil = tonumber(p2 and string.sub(curLease, p1 + 1, p2 - 1) or string.sub(curLease, p1 + 1)); " +
                    "        if leaseUntil and leaseUntil > now then " +
                    "          canClaim = false; " +
                    "          redis.call('ZADD', KEYS[2], leaseUntil, id); " +
                    "        else " +
                    "          reclaimed = '1'; " +
                    "        end; " +
                    "      end; " +
                    "    end; " +
                    "    if canClaim then " +
                    "      redis.call('HSET', KEYS[3], id, leaseVal); " +
                    "      redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), id); " +
                    "      table.insert(res, id); " +
                    "      table.insert(res, payload); " +
                    "      table.insert(res, reclaimed); " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "return res", List.class);

    /**
     * P1-02 & P1-R05 幂等命中 published=false 时的单任务原子抢占：
     * 在同一 Lua 内校验未撤回、载荷存在、ZSet 调度记录存在且已到期（score <= now），且无有效租约。
     * 退避期间（score > now）或缺少调度记录时均保守拒绝，不发布、不计次、不改写原调度时间。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=RECALLED_KEY
     * ARGV[1]=taskId, ARGV[2]=nowMs, ARGV[3]=newLeaseUntilMs, ARGV[4]=claimToken, ARGV[5]=instanceId
     * 返回：{status, payloadJson}
     * status: 1=抢占成功, -1=租约有效或仍在退避期内, 0=任务不存在, -2=缺少调度记录(异常保守拒绝), -3=消息已撤回
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_SINGLE_EXPIRED_TASK = new DefaultRedisScript<>(
            "if KEYS[4] and KEYS[4] ~= '' and redis.call('EXISTS', KEYS[4]) == 1 then return {'-3', ''} end; " +
                    "local payload = redis.call('HGET', KEYS[1], ARGV[1]); " +
                    "if not payload then return {'0', ''} end; " +
                    "local scoreStr = redis.call('ZSCORE', KEYS[2], ARGV[1]); " +
                    "if not scoreStr then return {'-2', ''} end; " +
                    "local nextDue = tonumber(scoreStr); " +
                    "local now = tonumber(ARGV[2]); " +
                    "if not nextDue or nextDue > now then return {'-1', ''} end; " +
                    "local curLease = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if curLease then " +
                    "  local p1 = string.find(curLease, '|'); " +
                    "  if p1 then " +
                    "    local p2 = string.find(curLease, '|', p1 + 1); " +
                    "    local leaseUntil = tonumber(p2 and string.sub(curLease, p1 + 1, p2 - 1) or string.sub(curLease, p1 + 1)); " +
                    "    if leaseUntil and leaseUntil > now then " +
                    "      return {'-1', ''}; " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "local leaseVal = ARGV[4] .. '|' .. ARGV[3] .. '|' .. ARGV[5]; " +
                    "redis.call('HSET', KEYS[3], ARGV[1], leaseVal); " +
                    "redis.call('ZADD', KEYS[2], tonumber(ARGV[3]), ARGV[1]); " +
                    "return {'1', payload}", List.class);

    /**
     * P1-03 发送前复核并续租：校验未撤回、任务存在、令牌匹配且租约仍有效，避免慢批次中后部任务已过期却继续投递。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=RECALLED_KEY, KEYS[5]=PENDING
     * ARGV[1]=taskId, ARGV[2]=claimToken, ARGV[3]=nowMs, ARGV[4]=newLeaseUntilMs, ARGV[5]=instanceId
     * 返回：2=暂存状态有效，1=已续租但需回源，0=失效，-1=已撤回
     */
    private static final DefaultRedisScript<Long> VERIFY_AND_RENEW_LEASE = new DefaultRedisScript<>(
            "if KEYS[4] ~= '' and redis.call('EXISTS', KEYS[4]) == 1 then return -1 end; " +
                    "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then return 0 end; " +
                    "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "if not p1 then return 0 end; " +
                    "local owner = string.sub(cur, 1, p1 - 1); " +
                    "if owner ~= ARGV[2] then return 0 end; " +
                    "local p2 = string.find(cur, '|', p1 + 1); " +
                    "local leaseUntil = tonumber(p2 and string.sub(cur, p1 + 1, p2 - 1) or string.sub(cur, p1 + 1)); " +
                    "if not leaseUntil or leaseUntil <= tonumber(ARGV[3]) then return 0 end; " +
                    "local leaseVal = ARGV[2] .. '|' .. ARGV[4] .. '|' .. ARGV[5]; " +
                    "redis.call('HSET', KEYS[3], ARGV[1], leaseVal); " +
                    "redis.call('ZADD', KEYS[2], tonumber(ARGV[4]), ARGV[1]); " +
                    "local raw = redis.call('HGET', KEYS[5], ARGV[1]); " +
                    "if raw then " +
                    "  local ok, msg = pcall(cjson.decode, raw); " +
                    "  if ok and type(msg) == 'table' and type(msg.status) == 'number' then " +
                    "    if msg.status == " + MessageStatus.RECALL.code() + " then return -1 end; " +
                    "    return 2; " +
                    "  end; " +
                    "end; " +
                    "return 1", Long.class);

    /**
     * Broker 确认全部目标成功后原子清理待投递任务，并同步将幂等记录标记为 published=1。
     * P1-03：严格校验任务存在、租约存在、令牌匹配且租约未过期。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=CREATED_ZSET, KEYS[5]=idempKey(可为空)
     * ARGV[1]=taskId, ARGV[2]=claimToken, ARGV[3]=nowMs
     */
    private static final DefaultRedisScript<Long> COMPLETE_DELIVERY = new DefaultRedisScript<>(
            "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then return 0 end; " +
                    "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "if not p1 then return 0 end; " +
                    "local owner = string.sub(cur, 1, p1 - 1); " +
                    "if owner ~= ARGV[2] then return 0 end; " +
                    "local p2 = string.find(cur, '|', p1 + 1); " +
                    "local leaseUntil = tonumber(p2 and string.sub(cur, p1 + 1, p2 - 1) or string.sub(cur, p1 + 1)); " +
                    "if not leaseUntil or leaseUntil <= tonumber(ARGV[3]) then return 0 end; " +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[2], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[4], ARGV[1]); " +
                    "if KEYS[5] and KEYS[5] ~= '' then " +
                    "  local iv = redis.call('GET', KEYS[5]); " +
                    "  if iv and string.sub(iv, -2) == '|0' then " +
                    "    redis.call('SET', KEYS[5], string.sub(iv, 1, -3) .. '|1', 'KEEPTTL'); " +
                    "  end; " +
                    "end; " +
                    "return 1", Long.class);

    /**
     * 部分失败或重试失败后原子更新剩余待重试终端并按退避时间重新入调度队列（同时释放当前租约）。
     * P1-03：严格校验任务存在、租约存在、令牌匹配且租约未过期，阻止过期 Worker 复活已完成或已取消的任务。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE
     * ARGV[1]=taskId, ARGV[2]=claimToken, ARGV[3]=nowMs, ARGV[4]=updatedPayloadJson, ARGV[5]=nextRetryAtMs
     */
    private static final DefaultRedisScript<Long> RESCHEDULE_DELIVERY = new DefaultRedisScript<>(
            "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then return 0 end; " +
                    "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "if not p1 then return 0 end; " +
                    "local owner = string.sub(cur, 1, p1 - 1); " +
                    "if owner ~= ARGV[2] then return 0 end; " +
                    "local p2 = string.find(cur, '|', p1 + 1); " +
                    "local leaseUntil = tonumber(p2 and string.sub(cur, p1 + 1, p2 - 1) or string.sub(cur, p1 + 1)); " +
                    "if not leaseUntil or leaseUntil <= tonumber(ARGV[3]) then return 0 end; " +
                    "redis.call('HSET', KEYS[1], ARGV[1], ARGV[4]); " +
                    "redis.call('ZADD', KEYS[2], tonumber(ARGV[5]), ARGV[1]); " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-01：重试耗尽或载荷损坏时原子转入可重放投递死信（保留原载荷、失败目标、次数和原因），绝不按成功清理。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=CREATED_ZSET, KEYS[5]=DLQ_HASH
     * ARGV[1]=taskId, ARGV[2]=claimToken, ARGV[3]=nowMs, ARGV[4]=dlqRecordJson
     */
    private static final DefaultRedisScript<Long> MOVE_TO_DELIVERY_DLQ = new DefaultRedisScript<>(
            "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then return 0 end; " +
                    "local cur = redis.call('HGET', KEYS[3], ARGV[1]); " +
                    "if not cur then return 0 end; " +
                    "local p1 = string.find(cur, '|'); " +
                    "if not p1 then return 0 end; " +
                    "local owner = string.sub(cur, 1, p1 - 1); " +
                    "if owner ~= ARGV[2] then return 0 end; " +
                    "local p2 = string.find(cur, '|', p1 + 1); " +
                    "local leaseUntil = tonumber(p2 and string.sub(cur, p1 + 1, p2 - 1) or string.sub(cur, p1 + 1)); " +
                    "if not leaseUntil or leaseUntil <= tonumber(ARGV[3]) then return 0 end; " +
                    "redis.call('HSET', KEYS[5], ARGV[1], ARGV[4]); " +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[2], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[4], ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-01：重放投递死信任务回活跃待投递队列（已撤回消息直接清理 DLQ 且拒绝重放）。
     * KEYS[1]=DLQ_HASH, KEYS[2]=PAYLOAD, KEYS[3]=ZSET, KEYS[4]=CREATED_ZSET, KEYS[5]=RECALLED_KEY
     * ARGV[1]=taskId, ARGV[2]=replayedPayloadJson, ARGV[3]=nowMs, ARGV[4]=createdAtMs
     * 返回：1=已重放回队列, 0=DLQ 不存在, -1=消息已撤回并已丢弃
     */
    private static final DefaultRedisScript<Long> REPLAY_DELIVERY_DLQ = new DefaultRedisScript<>(
            "if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 0 then return 0 end; " +
                    "if KEYS[5] ~= '' and redis.call('EXISTS', KEYS[5]) == 1 then " +
                    "  redis.call('HDEL', KEYS[1], ARGV[1]); return -1; " +
                    "end; " +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "redis.call('HSET', KEYS[2], ARGV[1], ARGV[2]); " +
                    "redis.call('ZADD', KEYS[3], tonumber(ARGV[3]), ARGV[1]); " +
                    "redis.call('ZADD', KEYS[4], tonumber(ARGV[4]), ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-04：撤回时原子取消原待投递/死信任务并写入撤回标记，阻止旧 Worker 恢复或重推正文。
     * KEYS[1]=PAYLOAD, KEYS[2]=ZSET, KEYS[3]=LEASE, KEYS[4]=CREATED_ZSET, KEYS[5]=DLQ_HASH, KEYS[6]=RECALLED_KEY
     * ARGV[1]=taskId, ARGV[2]=ttlSeconds
     */
    private static final DefaultRedisScript<Long> CANCEL_FOR_RECALL = new DefaultRedisScript<>(
            "redis.call('SET', KEYS[6], '1', 'EX', tonumber(ARGV[2])); " +
                    "redis.call('HDEL', KEYS[1], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[2], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[3], ARGV[1]); " +
                    "redis.call('ZREM', KEYS[4], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[5], ARGV[1]); " +
                    "return 1", Long.class);

    public enum ClaimOutcome {
        CLAIMED,
        ACTIVE_LEASE,
        NOT_FOUND
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PendingPrivateDeliveryTask {
        private Long messageId;
        private Long seqNo;
        private String convKey;
        private String routeKey;
        private IMUserInfo sender;
        private Long recvId;
        private List<Integer> recvTerminals;
        private Boolean sendToSelf;
        private Boolean sendResult;
        private PrivateMessageVO data;
        private String idempKey;
        /** 首次派发前为 null（表示需全量投递）；部分失败后仅存剩余未成功的接收端 */
        private List<IMUserInfo> remainingRecvTargets;
        /** 首次派发前为 null；部分失败后仅存剩余未成功的发送方其他终端 */
        private List<IMUserInfo> remainingSelfTargets;
        private int attempt;
        private long createdAtMs;
        /** 已由 Broker 确认成功的接收端（按目标记录确认状态） */
        private List<IMUserInfo> confirmedRecvTargets;
        /** 已由 Broker 确认成功的发送方其他终端 */
        private List<IMUserInfo> confirmedSelfTargets;

        public PendingPrivateDeliveryTask(Long messageId, Long seqNo, String convKey, String routeKey,
                                          IMUserInfo sender, Long recvId, List<Integer> recvTerminals,
                                          Boolean sendToSelf, Boolean sendResult, PrivateMessageVO data,
                                          String idempKey, List<IMUserInfo> remainingRecvTargets,
                                          List<IMUserInfo> remainingSelfTargets, int attempt, long createdAtMs) {
            this(messageId, seqNo, convKey, routeKey, sender, recvId, recvTerminals, sendToSelf, sendResult,
                    data, idempKey, remainingRecvTargets, remainingSelfTargets, attempt, createdAtMs,
                    new ArrayList<>(), new ArrayList<>());
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DeliveryDlqRecord {
        private Long taskId;
        private String rawPayloadJson;
        private PendingPrivateDeliveryTask task;
        private List<IMUserInfo> failedRecvTargets;
        private List<IMUserInfo> failedSelfTargets;
        private List<IMUserInfo> confirmedRecvTargets;
        private List<IMUserInfo> confirmedSelfTargets;
        private int attempts;
        private String reason;
        private long movedAtMs;
    }

    private final StringRedisTemplate redis;
    private final IMClient imClient;
    private final MessageObservabilityMetrics observabilityMetrics;
    private final int maxRetries;
    private final long leaseDurationMs;
    private final int claimBatchSize;
    private final String instanceId = "inst-" + UUID.randomUUID().toString().substring(0, 8);
    private volatile Predicate<Long> recalledChecker;
    private volatile java.util.function.LongSupplier clock = System::currentTimeMillis;
    private volatile boolean customClockInstalled = false;

    public void setClock(java.util.function.LongSupplier clock) {
        this.clock = clock != null ? clock : System::currentTimeMillis;
        this.customClockInstalled = clock != null;
    }

    public long currentTimeMs() {
        return clock.getAsLong();
    }

    @Autowired
    public PrivateDeliveryCompensationService(StringRedisTemplate redis,
                                              IMClient imClient,
                                              ObjectProvider<MessageObservabilityMetrics> metricsProvider,
                                              @Value("${im.message.private-compensation.max-retries:5}") int maxRetries,
                                              @Value("${im.message.private-compensation.lease-ms:15000}") long leaseDurationMs,
                                              @Value("${im.message.private-compensation.claim-batch-size:10}") int claimBatchSize) {
        this(redis, imClient,
                metricsProvider == null ? null : metricsProvider.getIfAvailable(),
                maxRetries, leaseDurationMs, claimBatchSize);
    }

    public PrivateDeliveryCompensationService(StringRedisTemplate redis,
                                              IMClient imClient,
                                              MessageObservabilityMetrics observabilityMetrics,
                                              int maxRetries,
                                              long leaseDurationMs) {
        this(redis, imClient, observabilityMetrics, maxRetries, leaseDurationMs, DEFAULT_CLAIM_BATCH);
    }

    public PrivateDeliveryCompensationService(StringRedisTemplate redis,
                                              IMClient imClient,
                                              MessageObservabilityMetrics observabilityMetrics,
                                              int maxRetries,
                                              long leaseDurationMs,
                                              int claimBatchSize) {
        this.redis = redis;
        this.imClient = imClient;
        this.observabilityMetrics = observabilityMetrics;
        this.maxRetries = Math.max(1, maxRetries);
        this.leaseDurationMs = Math.max(2000L, leaseDurationMs);
        this.claimBatchSize = Math.max(1, claimBatchSize);
    }

    public void setRecalledChecker(Predicate<Long> recalledChecker) {
        this.recalledChecker = recalledChecker;
    }

    @PostConstruct
    void registerMetrics() {
        if (observabilityMetrics != null) {
            observabilityMetrics.registerStoreGauge(
                    "im.private.delivery.pending.count",
                    "Pending private message delivery tasks awaiting Kafka confirmation or compensation",
                    this,
                    PrivateDeliveryCompensationService::getPendingDeliveryCount);
            observabilityMetrics.registerStoreGauge(
                    "im.private.delivery.oldest.age.ms",
                    "Age in milliseconds of the oldest pending private delivery task by creation time",
                    this,
                    PrivateDeliveryCompensationService::getOldestPendingDeliveryAgeMs);
            observabilityMetrics.registerStoreGauge(
                    "im.private.delivery.dlq.count",
                    "Private message delivery tasks moved to replayable DLQ after retry exhaustion or payload corruption",
                    this,
                    PrivateDeliveryCompensationService::getDeliveryDlqCount);
        }
    }

    public static String recalledKey(Long messageId) {
        return RedisKey.IM_PRIVATE_MESSAGE_RECALLED + ":" + messageId;
    }

    public long getLeaseDurationMs() {
        return leaseDurationMs;
    }

    public int getClaimBatchSize() {
        return claimBatchSize;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public String newClaimToken() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    public long getPendingDeliveryCount() {
        Long count = redis.opsForZSet().zCard(RedisKey.IM_PRIVATE_DELIVERY_ZSET);
        return count == null ? 0L : count;
    }

    public long getDeliveryDlqCount() {
        Long count = redis.opsForHash().size(RedisKey.IM_PRIVATE_DELIVERY_DLQ);
        return count == null ? 0L : count;
    }

    /**
     * P2-05：按任务真实创建时间索引 {@code IM_PRIVATE_DELIVERY_CREATED} 统计最老待投递积压年龄，
     * 避免退避重排后的 {@code nextRetryAt} 掩盖真实最老任务；若索引为空则回退扫描调度队首兼容升级窗口。
     */
    public long getOldestPendingDeliveryAgeMs() {
        Set<ZSetOperations.TypedTuple<String>> oldestCreated =
                redis.opsForZSet().rangeWithScores(RedisKey.IM_PRIVATE_DELIVERY_CREATED, 0, 0);
        if (oldestCreated != null && !oldestCreated.isEmpty()) {
            ZSetOperations.TypedTuple<String> tuple = oldestCreated.iterator().next();
            if (tuple != null && tuple.getScore() != null && tuple.getScore() > 0) {
                return Math.max(0L, System.currentTimeMillis() - tuple.getScore().longValue());
            }
        }
        Set<String> first = redis.opsForZSet().range(RedisKey.IM_PRIVATE_DELIVERY_ZSET, 0, 0);
        if (first == null || first.isEmpty()) {
            return 0L;
        }
        String taskId = first.iterator().next();
        Object raw = redis.opsForHash().get(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, taskId);
        if (raw == null) {
            return 0L;
        }
        PendingPrivateDeliveryTask task = JSON.parseObject(raw.toString(), PendingPrivateDeliveryTask.class);
        if (task == null || task.getCreatedAtMs() <= 0) {
            return 0L;
        }
        return Math.max(0L, System.currentTimeMillis() - task.getCreatedAtMs());
    }

    /**
     * P1-04：撤回原消息时原子取消待投递/死信任务并写入撤回标记，阻止后台 Worker 恢复或重推正文。
     */
    public void cancelForRecall(Long messageId) {
        if (messageId == null) {
            return;
        }
        redis.execute(
                CANCEL_FOR_RECALL,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                        RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        RedisKey.IM_PRIVATE_DELIVERY_DLQ,
                        recalledKey(messageId)),
                messageId.toString(),
                Long.toString(RECALL_MARK_TTL_SECONDS)
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation("cancelled_recall");
        }
    }

    public boolean isRecalled(Long messageId) {
        if (messageId == null) {
            return false;
        }
        if (Boolean.TRUE.equals(redis.hasKey(recalledKey(messageId)))) {
            return true;
        }
        Predicate<Long> checker = this.recalledChecker;
        if (checker != null) {
            try {
                if (checker.test(messageId)) {
                    cancelForRecall(messageId);
                    return true;
                }
            } catch (Exception e) {
                log.warn("复核消息撤回状态失败, msgId={}", messageId, e);
            }
        }
        return false;
    }

    /**
     * 仅在 Kafka Broker 确认全部目标成功后调用：严格校验任务存在、令牌匹配且租约未过期后，
     * 原子清理独立待投递载荷/调度/租约/创建时间索引，并同步置幂等键 published=1。
     */
    public boolean completeDelivery(Long messageId, String claimToken, String idempKey) {
        return completeDelivery(messageId, claimToken, idempKey, currentTimeMs());
    }

    public boolean completeDelivery(Long messageId, String claimToken, String idempKey, long nowMs) {
        if (messageId == null || StrUtil.isBlank(claimToken)) {
            return false;
        }
        long luaStart = System.nanoTime();
        Long ok = redis.execute(
                COMPLETE_DELIVERY,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                        RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        idempKey == null ? "" : idempKey),
                messageId.toString(),
                claimToken,
                Long.toString(nowMs)
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateLuaDuration("delivery_ack", System.nanoTime() - luaStart);
        }
        boolean completed = ok != null && ok > 0;
        if (!completed && observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation("lease_lost");
        }
        return completed;
    }

    /**
     * 主线程首次派发出现部分/全部节点失败时，按目标记录 Broker 确认与失败集合，
     * 校验租约有效后仅保留失败终端并按基础退避时间释放租约交由补偿队列重试。
     */
    public boolean recordPartialFailure(PendingPrivateDeliveryTask task,
                                        String claimToken,
                                        PrivateDispatchReport report,
                                        long nowMs) {
        if (task == null || task.getMessageId() == null || StrUtil.isBlank(claimToken)
                || report == null || !report.hasFailures()) {
            return false;
        }
        mergeConfirmedTargets(task, report);
        task.setRemainingRecvTargets(new ArrayList<>(report.getFailedReceivers()));
        task.setRemainingSelfTargets(new ArrayList<>(report.getFailedSelfTargets()));
        task.setAttempt(0);
        long nextRetryAt = nowMs + BASE_BACKOFF_MS;
        Long ok = redis.execute(
                RESCHEDULE_DELIVERY,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE),
                task.getMessageId().toString(),
                claimToken,
                Long.toString(nowMs),
                JSON.toJSONString(task),
                Long.toString(nextRetryAt)
        );
        boolean rescheduled = ok != null && ok > 0;
        if (!rescheduled) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_lost");
            }
            log.warn("私聊部分失败重排被拒绝（租约失效或任务已变更）: msgId={}, seqNo={}",
                    task.getMessageId(), task.getSeqNo());
            return false;
        }
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation("partial_retry");
        }
        log.warn("私聊消息部分网关投递失败，已转入补偿队列: msgId={}, seqNo={}, failedRecv={}, failedSelf={}",
                task.getMessageId(), task.getSeqNo(),
                report.getFailedReceivers().size(), report.getFailedSelfTargets().size());
        return true;
    }

    /**
     * P1-02 & P1-R05：幂等命中 published=false 时，绝不绕过租约或指数退避直接重复投递；
     * 在同一 Lua 中核查未撤回、载荷与调度记录存在、score <= now 且无有效租约后才允许抢占。
     */
    public ClaimOutcome tryClaimAndDispatchExpired(Long messageId) {
        return tryClaimAndDispatchExpired(messageId, currentTimeMs());
    }

    public ClaimOutcome tryClaimAndDispatchExpired(Long messageId, long nowMs) {
        if (messageId == null) {
            return ClaimOutcome.NOT_FOUND;
        }
        if (isRecalled(messageId)) {
            return ClaimOutcome.NOT_FOUND;
        }
        long claimNow = customClockInstalled ? currentTimeMs() : nowMs;
        String claimToken = newClaimToken();
        long newLeaseUntilMs = claimNow + leaseDurationMs;
        List<?> result;
        try {
            result = redis.execute(
                    CLAIM_SINGLE_EXPIRED_TASK,
                    List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                            RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                            RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                            recalledKey(messageId)),
                    messageId.toString(),
                    Long.toString(claimNow),
                    Long.toString(newLeaseUntilMs),
                    claimToken,
                    instanceId
            );
        } catch (Exception e) {
            log.warn("单任务抢占待投递任务失败，保守拒绝本次补发, msgId={}", messageId, e);
            return ClaimOutcome.ACTIVE_LEASE;
        }
        if (result == null || result.size() < 2) {
            return ClaimOutcome.NOT_FOUND;
        }
        String status = result.get(0).toString();
        if ("-1".equals(status)) {
            return ClaimOutcome.ACTIVE_LEASE;
        }
        if ("-2".equals(status)) {
            log.error("待投递任务存在载荷但缺少调度 ZSet 记录，保守拒绝抢占以防异常重复投递, msgId={}", messageId);
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("schedule_missing");
            }
            return ClaimOutcome.ACTIVE_LEASE;
        }
        if ("-3".equals(status)) {
            cancelForRecall(messageId);
            return ClaimOutcome.NOT_FOUND;
        }
        if (!"1".equals(status)) {
            return ClaimOutcome.NOT_FOUND;
        }
        String payloadJson = result.get(1).toString();
        java.util.function.LongSupplier stepClock = customClockInstalled ? this.clock : () -> claimNow;
        processSingleClaimedTask(messageId.toString(), payloadJson, claimToken, stepClock);
        return ClaimOutcome.CLAIMED;
    }

    /**
     * P1-R04：供首发、撤回通知与后台补偿共享的发送前租约与撤回校验入口。
     * 仅当返回 1（任务存在、令牌匹配、租约未过期、未撤回并完成续租）时允许发送；
     * 空返回、Redis 异常、撤回或租约失效均停止发送。
     */
    public boolean verifyAndRenewLeaseBeforeSend(Long messageId, String claimToken) {
        if (messageId == null || StrUtil.isBlank(claimToken)) {
            return false;
        }
        long nowMs = currentTimeMs();
        Long status = verifyAndRenewLease(messageId.toString(), messageId, claimToken, nowMs);
        if (status == null) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_verify_error");
            }
            log.warn("发送前租约复核返回空或异常，停止本次发布: msgId={}", messageId);
            return false;
        }
        if (status < 0) {
            cancelForRecall(messageId);
            log.info("发送前检测到消息已撤回，停止本次发布: msgId={}", messageId);
            return false;
        }
        if (status == 0) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_lost");
            }
            log.warn("发送前租约复核失效，停止本次发布: msgId={}", messageId);
            return false;
        }
        if (status != 2 && isRecalled(messageId)) {
            cancelForRecall(messageId);
            return false;
        }
        return true;
    }

    /**
     * P1-01：列出所有待人工或自动恢复重放的投递死信记录。
     */
    public List<DeliveryDlqRecord> listDeliveryDlq() {
        Map<Object, Object> entries = redis.opsForHash().entries(RedisKey.IM_PRIVATE_DELIVERY_DLQ);
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<DeliveryDlqRecord> records = new ArrayList<>(entries.size());
        for (Object val : entries.values()) {
            if (val != null) {
                try {
                    records.add(JSON.parseObject(val.toString(), DeliveryDlqRecord.class));
                } catch (Exception e) {
                    log.warn("解析投递死信记录失败: {}", val, e);
                }
            }
        }
        return records;
    }

    /**
     * P1-01：将指定投递死信任务原子重放回待投递队列（保留原载荷、原消息 ID/序号与剩余失败目标，重置重试计数）。
     */
    public boolean replayDeliveryDlq(Long taskId, long nowMs) {
        if (taskId == null) {
            return false;
        }
        Object raw = redis.opsForHash().get(RedisKey.IM_PRIVATE_DELIVERY_DLQ, taskId.toString());
        if (raw == null) {
            return false;
        }
        DeliveryDlqRecord record;
        try {
            record = JSON.parseObject(raw.toString(), DeliveryDlqRecord.class);
        } catch (Exception e) {
            log.error("投递死信记录损坏无法重放, taskId={}", taskId, e);
            return false;
        }
        if (record == null || record.getTask() == null || record.getTask().getData() == null) {
            log.warn("投递死信缺少可重放任务载荷，需人工修复, taskId={}", taskId);
            return false;
        }
        if (isRecalled(taskId)) {
            cancelForRecall(taskId);
            return false;
        }
        PendingPrivateDeliveryTask task = record.getTask();
        task.setAttempt(0);
        long createdAtMs = task.getCreatedAtMs() > 0 ? task.getCreatedAtMs() : nowMs;
        Long ok = redis.execute(
                REPLAY_DELIVERY_DLQ,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_DLQ,
                        RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        recalledKey(taskId)),
                taskId.toString(),
                JSON.toJSONString(task),
                Long.toString(nowMs),
                Long.toString(createdAtMs)
        );
        boolean replayed = ok != null && ok > 0;
        if (replayed && observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation("dlq_replayed");
        }
        return replayed;
    }

    public int replayAllDeliveryDlq(long nowMs) {
        List<DeliveryDlqRecord> records = listDeliveryDlq();
        int replayed = 0;
        for (DeliveryDlqRecord record : records) {
            if (record != null && record.getTaskId() != null && replayDeliveryDlq(record.getTaskId(), nowMs)) {
                replayed++;
            }
        }
        return replayed;
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduledProcess() {
        processDueDeliveries();
    }

    /**
     * P1-R04：使用实时/注入时钟执行补偿领取与逐条发送；每条消息发送前和每次写状态均重新取当前时间，
     * 避免慢批次中沿用批次起始时间导致已过期租约被错误续租。
     */
    public int processDueDeliveries() {
        return processDueDeliveriesInternal(this.clock);
    }

    /**
     * 多实例原子抢占到期或租约超时的私聊待投递任务并执行补偿投递（支持测试指定时间点或注入可推进时钟）。
     */
    public int processDueDeliveries(long nowMs) {
        return processDueDeliveriesInternal(customClockInstalled ? this.clock : () -> nowMs);
    }

    private int processDueDeliveriesInternal(java.util.function.LongSupplier timeSource) {
        long claimNowMs = timeSource.getAsLong();
        String claimToken = newClaimToken();
        long newLeaseUntilMs = claimNowMs + leaseDurationMs;
        long luaStart = System.nanoTime();
        List<?> claimed = redis.execute(
                CLAIM_DUE_TASKS,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                        RedisKey.IM_PRIVATE_DELIVERY_CREATED),
                Long.toString(claimNowMs),
                Integer.toString(claimBatchSize),
                Long.toString(newLeaseUntilMs),
                claimToken,
                instanceId
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateLuaDuration("delivery_claim", System.nanoTime() - luaStart);
        }
        if (claimed == null || claimed.isEmpty()) {
            return 0;
        }
        int processed = 0;
        for (int i = 0; i + 2 < claimed.size(); i += 3) {
            String taskId = claimed.get(i).toString();
            String payloadJson = claimed.get(i + 1).toString();
            boolean reclaimed = "1".equals(claimed.get(i + 2).toString());
            if (reclaimed && observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_reclaimed");
            }
            processed++;
            try {
                processSingleClaimedTask(taskId, payloadJson, claimToken, timeSource);
            } catch (Exception e) {
                log.error("处理私聊待投递补偿任务未捕获异常（已隔离，不影响批次后续任务）, taskId={}", taskId, e);
            }
        }
        return processed;
    }

    private void processSingleClaimedTask(String taskId,
                                          String payloadJson,
                                          String claimToken,
                                          java.util.function.LongSupplier timeSource) {
        Long msgIdFromKey = parseLong(taskId);
        // P1-03 & P1-R04：每条消息发送前重新取当前时间复核并续租，空返回或异常一律停止发送
        long verifyNowMs = timeSource.getAsLong();
        Long renewStatus = verifyAndRenewLease(taskId, msgIdFromKey, claimToken, verifyNowMs);
        if (renewStatus == null) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_verify_error");
            }
            log.warn("发送前租约复核返回空或异常，停止本次补偿投递: taskId={}", taskId);
            return;
        }
        if (renewStatus < 0) {
            cancelForRecall(msgIdFromKey);
            return;
        }
        if (renewStatus == 0) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_lost");
            }
            log.warn("发送前租约复核失败，放弃本次补偿投递: taskId={}", taskId);
            return;
        }

        PendingPrivateDeliveryTask task;
        try {
            task = JSON.parseObject(payloadJson, PendingPrivateDeliveryTask.class);
        } catch (Exception e) {
            log.error("私聊待投递载荷反序列化异常，原子转入投递死信等待修复重放, taskId={}", taskId, e);
            moveToDeliveryDlq(msgIdFromKey, taskId, claimToken, payloadJson, null,
                    "payload_deserialization_failed: " + e.getMessage(), timeSource.getAsLong());
            return;
        }
        if (task == null || task.getData() == null) {
            log.error("私聊待投递载荷缺少消息体，原子转入投递死信, taskId={}", taskId);
            moveToDeliveryDlq(msgIdFromKey, taskId, claimToken, payloadJson, task,
                    "empty_payload_or_data", timeSource.getAsLong());
            return;
        }
        Long msgId = task.getMessageId() != null ? task.getMessageId() : msgIdFromKey;
        task.setMessageId(msgId);
        if (task.getData().getId() == null && msgId != null) {
            task.getData().setId(msgId);
        }
        if (task.getData().getSeqNo() == null && task.getSeqNo() != null) {
            task.getData().setSeqNo(task.getSeqNo());
        }
        // P1-04：发送前再次复核最新撤回状态（含暂存/DB 实时状态），防止撤回后正文再推送或触发离线预览
        if (isRecalled(msgId)) {
            cancelForRecall(msgId);
            log.info("消息已撤回，终止原待投递任务补偿: msgId={}, seqNo={}", msgId, task.getSeqNo());
            return;
        }
        try {
            PrivateDispatchReport report = dispatchTask(task);
            long writeNowMs = timeSource.getAsLong();
            if (report == null || !report.hasFailures()) {
                boolean completed = completeDelivery(msgId, claimToken, task.getIdempKey(), writeNowMs);
                if (completed && observabilityMetrics != null) {
                    observabilityMetrics.recordPrivateDeliveryCompensation("recovered");
                    if (report != null && !report.getOfflineReceivers().isEmpty()) {
                        observabilityMetrics.recordPrivateDeliveryCompensation("offline_fallback");
                    }
                }
                log.info("私聊待投递任务补偿成功: msgId={}, seqNo={}, attempt={}, completed={}",
                        msgId, task.getSeqNo(), task.getAttempt() + 1, completed);
                return;
            }
            handleRetryFailure(task, payloadJson, claimToken, report, writeNowMs, null);
        } catch (RuntimeException e) {
            handleRetryFailure(task, payloadJson, claimToken, null, timeSource.getAsLong(), e);
        }
    }

    private Long verifyAndRenewLease(String taskId, Long msgId, String claimToken, long nowMs) {
        String recallKey = msgId != null ? recalledKey(msgId) : "";
        try {
            return redis.execute(
                    VERIFY_AND_RENEW_LEASE,
                    List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                            RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                            RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                            recallKey, RedisKey.IM_PRIVATE_MESSAGE_PENDING),
                    taskId,
                    claimToken,
                    Long.toString(nowMs),
                    Long.toString(nowMs + leaseDurationMs),
                    instanceId
            );
        } catch (Exception e) {
            log.warn("执行 VERIFY_AND_RENEW_LEASE 异常, taskId={}", taskId, e);
            return null;
        }
    }

    private PrivateDispatchReport dispatchTask(PendingPrivateDeliveryTask task) {
        if (task.getRemainingRecvTargets() == null && task.getRemainingSelfTargets() == null) {
            IMPrivateMessage<PrivateMessageVO> msg = new IMPrivateMessage<>();
            msg.setSender(task.getSender());
            msg.setRecvId(task.getRecvId());
            msg.setRecvTerminals(task.getRecvTerminals() != null && !task.getRecvTerminals().isEmpty()
                    ? task.getRecvTerminals() : IMTerminalType.validCodes());
            msg.setSendToSelf(Boolean.TRUE.equals(task.getSendToSelf()));
            msg.setSendResult(Boolean.TRUE.equals(task.getSendResult()));
            msg.setRouteKey(task.getRouteKey());
            msg.setData(task.getData());
            return imClient.sendPrivateMessageWithReport(msg);
        }
        return imClient.sendPrivateTargetsWithReport(
                task.getSender(),
                task.getRemainingRecvTargets(),
                task.getRemainingSelfTargets(),
                Boolean.TRUE.equals(task.getSendResult()),
                task.getData(),
                task.getRouteKey()
        );
    }

    private void handleRetryFailure(PendingPrivateDeliveryTask task,
                                    String rawPayloadJson,
                                    String claimToken,
                                    PrivateDispatchReport report,
                                    long nowMs,
                                    RuntimeException cause) {
        int nextAttempt = task.getAttempt() + 1;
        if (report != null) {
            mergeConfirmedTargets(task, report);
            task.setRemainingRecvTargets(new ArrayList<>(report.getFailedReceivers()));
            task.setRemainingSelfTargets(new ArrayList<>(report.getFailedSelfTargets()));
        }
        task.setAttempt(nextAttempt);
        if (nextAttempt >= maxRetries) {
            // P1-01：重试耗尽不得按成功清理，原子转入可重放投递死信，待 Kafka 恢复后重放
            String reason = cause != null
                    ? ("max_retries_exhausted: " + cause.getMessage())
                    : "max_retries_exhausted";
            boolean moved = moveToDeliveryDlq(task.getMessageId(), task.getMessageId().toString(),
                    claimToken, rawPayloadJson, task, reason, nowMs);
            log.error("私聊待投递任务重试耗尽，已原子转入投递死信待恢复重放: msgId={}, seqNo={}, attempts={}, moved={}",
                    task.getMessageId(), task.getSeqNo(), nextAttempt, moved, cause);
            return;
        }
        long backoffMs = computeBackoffMs(nextAttempt);
        Long ok = redis.execute(
                RESCHEDULE_DELIVERY,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE),
                task.getMessageId().toString(),
                claimToken,
                Long.toString(nowMs),
                JSON.toJSONString(task),
                Long.toString(nowMs + backoffMs)
        );
        if (ok == null || ok <= 0) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateDeliveryCompensation("lease_lost");
            }
            log.warn("私聊待投递重排被拒绝（租约已失效或任务已完成/取消）: msgId={}, seqNo={}",
                    task.getMessageId(), task.getSeqNo());
            return;
        }
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation("retry_failed");
        }
        log.warn("私聊待投递补偿失败，将在{}ms后重试: msgId={}, seqNo={}, attempt={}",
                backoffMs, task.getMessageId(), task.getSeqNo(), nextAttempt, cause);
    }

    private boolean moveToDeliveryDlq(Long msgId,
                                      String taskId,
                                      String claimToken,
                                      String rawPayloadJson,
                                      PendingPrivateDeliveryTask task,
                                      String reason,
                                      long nowMs) {
        DeliveryDlqRecord dlqRecord = new DeliveryDlqRecord(
                msgId,
                rawPayloadJson,
                task,
                task != null && task.getRemainingRecvTargets() != null
                        ? new ArrayList<>(task.getRemainingRecvTargets()) : List.of(),
                task != null && task.getRemainingSelfTargets() != null
                        ? new ArrayList<>(task.getRemainingSelfTargets()) : List.of(),
                task != null && task.getConfirmedRecvTargets() != null
                        ? new ArrayList<>(task.getConfirmedRecvTargets()) : List.of(),
                task != null && task.getConfirmedSelfTargets() != null
                        ? new ArrayList<>(task.getConfirmedSelfTargets()) : List.of(),
                task != null ? task.getAttempt() : 0,
                StrUtil.sub(StrUtil.nullToEmpty(reason), 0, 500),
                nowMs
        );
        Long ok = redis.execute(
                MOVE_TO_DELIVERY_DLQ,
                List.of(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD,
                        RedisKey.IM_PRIVATE_DELIVERY_ZSET,
                        RedisKey.IM_PRIVATE_DELIVERY_LEASE,
                        RedisKey.IM_PRIVATE_DELIVERY_CREATED,
                        RedisKey.IM_PRIVATE_DELIVERY_DLQ),
                taskId,
                claimToken,
                Long.toString(nowMs),
                JSON.toJSONString(dlqRecord)
        );
        boolean moved = ok != null && ok > 0;
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateDeliveryCompensation(moved ? "moved_to_dlq" : "lease_lost");
        }
        return moved;
    }

    private static void mergeConfirmedTargets(PendingPrivateDeliveryTask task, PrivateDispatchReport report) {
        if (task == null || report == null) {
            return;
        }
        task.setConfirmedRecvTargets(mergeUsers(task.getConfirmedRecvTargets(), report.getSucceededReceivers()));
        task.setConfirmedSelfTargets(mergeUsers(task.getConfirmedSelfTargets(), report.getSucceededSelfTargets()));
    }

    private static List<IMUserInfo> mergeUsers(List<IMUserInfo> existing, List<IMUserInfo> added) {
        Map<String, IMUserInfo> merged = new LinkedHashMap<>();
        if (existing != null) {
            for (IMUserInfo u : existing) {
                if (u != null) {
                    merged.put(u.getId() + ":" + u.getTerminal(), u);
                }
            }
        }
        if (added != null) {
            for (IMUserInfo u : added) {
                if (u != null) {
                    merged.put(u.getId() + ":" + u.getTerminal(), u);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    static long computeBackoffMs(int attempt) {
        long shift = Math.min(10, Math.max(0, attempt - 1));
        return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << shift));
    }

    private static Long parseLong(String raw) {
        if (StrUtil.isBlank(raw)) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
