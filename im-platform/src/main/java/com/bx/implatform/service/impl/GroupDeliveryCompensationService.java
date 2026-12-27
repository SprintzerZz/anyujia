package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.GroupDispatchReport;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.vo.GroupMessageVO;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * P3-10 群消息部分节点 Kafka 投递失败补偿服务：
 * <ul>
 *     <li>当群消息已分配 {@code (id, seqNo)} 且写入暂存区，但部分或全部网关节点 Kafka 投递失败时，
 *         仅记录失败节点及其目标终端到 Redis 补偿队列，绝不重新分配 {@code seqNo} 或重复推送已成功节点；</li>
 *     <li>后台定时任务按指数退避（1s -> 2s -> 4s -> ...）重试失败节点；</li>
 *     <li>全部补偿完成后清理记录并标记幂等发布成功；耗尽重试后告警，由客户端 {@code seqNo + verifyTails + /sync} 兜底。</li>
 * </ul>
 */
@Slf4j
@Component
public class GroupDeliveryCompensationService {

    private static final int MAX_BATCH_PER_TICK = 50;
    private static final long BASE_BACKOFF_MS = 1000L;
    private static final long MAX_BACKOFF_MS = 30_000L;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PendingDeliveryTask {
        private Long messageId;
        private Long seqNo;
        private Long groupId;
        private Integer serverId;
        private IMUserInfo sender;
        private List<IMUserInfo> receivers;
        private GroupMessageVO data;
        private String routeKey;
        private Boolean sendResult;
        private String idempKey;
        private int attempt;
        private long createdAtMs;
    }

    private final StringRedisTemplate redis;
    private final RedissonClient redisson;
    private final IMClient imClient;
    private final GroupMessageBatchStore batchStore;
    private final MessageObservabilityMetrics observabilityMetrics;
    private final int maxRetries;

    @Autowired
    public GroupDeliveryCompensationService(StringRedisTemplate redis,
                                            RedissonClient redisson,
                                            IMClient imClient,
                                            GroupMessageBatchStore batchStore,
                                            ObjectProvider<MessageObservabilityMetrics> metricsProvider,
                                            @Value("${im.message.compensation.max-retries:5}") int maxRetries) {
        this(redis, redisson, imClient, batchStore,
                metricsProvider == null ? null : metricsProvider.getIfAvailable(), maxRetries);
    }

    public GroupDeliveryCompensationService(StringRedisTemplate redis,
                                            RedissonClient redisson,
                                            IMClient imClient,
                                            GroupMessageBatchStore batchStore,
                                            MessageObservabilityMetrics observabilityMetrics,
                                            int maxRetries) {
        this.redis = redis;
        this.redisson = redisson;
        this.imClient = imClient;
        this.batchStore = batchStore;
        this.observabilityMetrics = observabilityMetrics;
        this.maxRetries = Math.max(1, maxRetries);
    }

    /**
     * 将投递报告中的失败网关节点写入补偿队列（沿用原 messageId 与 seqNo）。
     */
    public int enqueueFailedServers(GroupMessageVO vo,
                                    IMUserInfo sender,
                                    String routeKey,
                                    Boolean sendResult,
                                    String idempKey,
                                    GroupDispatchReport report) {
        if (vo == null || report == null || !report.hasFailures()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int enqueued = 0;
        for (Map.Entry<Integer, List<IMUserInfo>> entry : report.getFailedServerReceivers().entrySet()) {
            Integer serverId = entry.getKey();
            List<IMUserInfo> receivers = entry.getValue();
            if (serverId == null || receivers == null || receivers.isEmpty()) {
                continue;
            }
            String taskKey = taskKey(vo.getId(), serverId);
            PendingDeliveryTask task = new PendingDeliveryTask(
                    vo.getId(), vo.getSeqNo(), vo.getGroupId(), serverId,
                    sender, receivers, vo, routeKey, sendResult, idempKey, 0, now);
            redis.opsForHash().put(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, taskKey, JSON.toJSONString(task));
            redis.opsForZSet().add(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, taskKey, now + BASE_BACKOFF_MS);
            enqueued++;
            if (observabilityMetrics != null) {
                observabilityMetrics.recordDeliveryCompensation("enqueued");
            }
        }
        if (enqueued > 0) {
            log.warn("群消息部分节点投递失败，已入队补偿: msgId={}, groupId={}, seqNo={}, failedNodes={}",
                    vo.getId(), vo.getGroupId(), vo.getSeqNo(), report.getFailedServerReceivers().keySet());
        }
        return enqueued;
    }

    @Scheduled(fixedDelay = 1000)
    public void scheduledRetry() {
        processDueRetries(System.currentTimeMillis());
    }

    /**
     * 执行到期的补偿任务，返回本次处理的任务数量（可由单测传入自定义时间戳确定性触发）。
     */
    public int processDueRetries(long nowMs) {
        RLock lock = redisson.getLock(RedisKey.IM_LOCK_GROUP_DELIVERY_RETRY);
        if (!lock.tryLock()) {
            return 0;
        }
        try {
            Set<String> dueKeys = redis.opsForZSet().rangeByScore(
                    RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, 0, nowMs, 0, MAX_BATCH_PER_TICK);
            if (dueKeys == null || dueKeys.isEmpty()) {
                return 0;
            }
            int processed = 0;
            for (String taskKey : dueKeys) {
                Object raw = redis.opsForHash().get(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, taskKey);
                if (raw == null) {
                    redis.opsForZSet().remove(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, taskKey);
                    continue;
                }
                PendingDeliveryTask task = JSON.parseObject(raw.toString(), PendingDeliveryTask.class);
                if (task == null || task.getServerId() == null || task.getReceivers() == null) {
                    removeTask(taskKey);
                    continue;
                }
                processed++;
                try {
                    imClient.pushGroupMessageToServer(
                            task.getServerId(), task.getSender(), task.getReceivers(),
                            task.getSendResult(), task.getData(), task.getRouteKey());
                    removeTask(taskKey);
                    if (task.getIdempKey() != null && batchStore != null) {
                        batchStore.markIdempotentPublished(task.getIdempKey());
                    }
                    if (observabilityMetrics != null) {
                        observabilityMetrics.recordDeliveryCompensation("recovered");
                    }
                    log.info("群消息节点投递补偿成功: msgId={}, groupId={}, seqNo={}, serverId={}, attempt={}",
                            task.getMessageId(), task.getGroupId(), task.getSeqNo(), task.getServerId(), task.getAttempt() + 1);
                } catch (RuntimeException e) {
                    int nextAttempt = task.getAttempt() + 1;
                    if (nextAttempt >= maxRetries) {
                        removeTask(taskKey);
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordDeliveryCompensation("exhausted");
                        }
                        log.error("群消息节点投递补偿耗尽，转交客户端尾部核对/补拉兜底: msgId={}, groupId={}, seqNo={}, serverId={}, attempts={}",
                                task.getMessageId(), task.getGroupId(), task.getSeqNo(), task.getServerId(), nextAttempt, e);
                    } else {
                        task.setAttempt(nextAttempt);
                        long backoffMs = computeBackoffMs(nextAttempt);
                        redis.opsForHash().put(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, taskKey, JSON.toJSONString(task));
                        redis.opsForZSet().add(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, taskKey, nowMs + backoffMs);
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordDeliveryCompensation("retry_failed");
                        }
                        log.warn("群消息节点投递补偿失败，将在{}ms后重试: msgId={}, serverId={}, attempt={}",
                                backoffMs, task.getMessageId(), task.getServerId(), nextAttempt);
                    }
                }
            }
            return processed;
        } finally {
            lock.unlock();
        }
    }

    static long computeBackoffMs(int attempt) {
        long shift = Math.min(10, Math.max(0, attempt - 1));
        return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << shift));
    }

    static String taskKey(Long msgId, Integer serverId) {
        return msgId + ":" + serverId;
    }

    private void removeTask(String taskKey) {
        redis.opsForHash().delete(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, taskKey);
        redis.opsForZSet().remove(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, taskKey);
    }
}
