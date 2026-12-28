package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.RouteKeyUtil;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.mapper.OpenWebhookOutboxMapper;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.vo.FriendVO;
import com.bx.implatform.vo.PrivateMessageVO;
import com.bx.implatform.vo.UserOnlineVO;
import jakarta.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P4-06 内部业务事务 Outbox 投递器（复用已有 {@code open_webhook_outbox} 表与 CAS 抢占/租约恢复机制）：
 * <ul>
 *     <li>不受 {@code open-platform.enabled} 控制，始终可用；</li>
 *     <li>通过固定前缀 {@code client_id = "internal:im-friend"} 与外部 OAuth Webhook 严格通道隔离；</li>
 *     <li>业务写库与 Outbox 插入处于同一本地事务，事务回滚不产生脏消息；</li>
 *     <li>{@code afterCommit} 立即异步唤醒投递降低延迟，定时扫描 + 过期租约回收负责提交后崩溃恢复；</li>
 *     <li>按 {@code convKey} 依自增 {@code id ASC} 顺序消费，防止好友快速添加/删除乱序，
 *         且提示消息复用固定 {@code localId = eventId} 配合发送幂等防重。</li>
 * </ul>
 */
@Slf4j
@Service
public class InternalOutboxDispatcher {

    public static final String INTERNAL_CLIENT_PREFIX = "internal:";
    public static final String CLIENT_IM_FRIEND = "internal:im-friend";
    public static final String EVENT_FRIEND_ADDED = "FRIEND_ADDED";
    public static final String EVENT_FRIEND_DELETED = "FRIEND_DELETED";

    private static final long BASE_BACKOFF_MS = 2000L;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FriendOutboxPayload {
        private String convKey;
        private Long actorId;
        private Integer actorTerminal;
        private Long targetId;
        private Long friendVersion;
        private FriendVO friendForActor;
        private FriendVO friendForTarget;
        /** P2-R01：actor -> target 方向的独立关系版本，避免用对端版本推进本端拉取游标 */
        private Long actorVersion;
        /** P2-R01：target -> actor 方向的独立关系版本 */
        private Long targetVersion;

        public FriendOutboxPayload(String convKey, Long actorId, Integer actorTerminal, Long targetId,
                                   Long friendVersion, FriendVO friendForActor, FriendVO friendForTarget) {
            this(convKey, actorId, actorTerminal, targetId, friendVersion, friendForActor, friendForTarget,
                    friendForActor != null && friendForActor.getVersion() != null ? friendForActor.getVersion() : friendVersion,
                    friendForTarget != null && friendForTarget.getVersion() != null ? friendForTarget.getVersion() : friendVersion);
        }
    }

    private final OpenWebhookOutboxMapper outboxMapper;
    private final PrivateMessageService privateMessageService;
    private final PrivateMessageBatchStore batchStore;
    private final IMClient imClient;
    private final MessageObservabilityMetrics observabilityMetrics;
    private final Executor deliveryExecutor;
    private final boolean ownsExecutor;
    private final int maxRetries;
    private final long leaseSeconds;

    @Autowired
    public InternalOutboxDispatcher(OpenWebhookOutboxMapper outboxMapper,
                                    @Lazy PrivateMessageService privateMessageService,
                                    @Lazy PrivateMessageBatchStore batchStore,
                                    @Lazy IMClient imClient,
                                    ObjectProvider<MessageObservabilityMetrics> metricsProvider,
                                    @Value("${im.message.internal-outbox.max-retries:8}") int maxRetries,
                                    @Value("${im.message.internal-outbox.lease-seconds:30}") long leaseSeconds) {
        this(outboxMapper, privateMessageService, batchStore, imClient,
                metricsProvider == null ? null : metricsProvider.getIfAvailable(),
                createDefaultExecutor(), true, maxRetries, leaseSeconds);
    }

    InternalOutboxDispatcher(OpenWebhookOutboxMapper outboxMapper,
                             PrivateMessageService privateMessageService,
                             PrivateMessageBatchStore batchStore,
                             IMClient imClient,
                             MessageObservabilityMetrics observabilityMetrics,
                             Executor deliveryExecutor,
                             int maxRetries,
                             long leaseSeconds) {
        this(outboxMapper, privateMessageService, batchStore, imClient, observabilityMetrics,
                deliveryExecutor, false, maxRetries, leaseSeconds);
    }

    private InternalOutboxDispatcher(OpenWebhookOutboxMapper outboxMapper,
                                     PrivateMessageService privateMessageService,
                                     PrivateMessageBatchStore batchStore,
                                     IMClient imClient,
                                     MessageObservabilityMetrics observabilityMetrics,
                                     Executor deliveryExecutor,
                                     boolean ownsExecutor,
                                     int maxRetries,
                                     long leaseSeconds) {
        this.outboxMapper = outboxMapper;
        this.privateMessageService = privateMessageService;
        this.batchStore = batchStore;
        this.imClient = imClient;
        this.observabilityMetrics = observabilityMetrics;
        this.deliveryExecutor = deliveryExecutor;
        this.ownsExecutor = ownsExecutor;
        this.maxRetries = Math.max(1, maxRetries);
        this.leaseSeconds = Math.max(5L, leaseSeconds);
    }

    private static ExecutorService createDefaultExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "internal-outbox-delivery-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        return new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(2048), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        if (ownsExecutor && deliveryExecutor instanceof ExecutorService exec) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 在当前业务本地事务内写入 Outbox 记录，并注册 afterCommit 立即异步唤醒投递器。
     */
    public OpenWebhookOutbox enqueueFriendEvent(String eventType, FriendOutboxPayload payload) {
        // 固定 <= 32 字符，既作 Outbox 唯一 event_id，又可直接复用为提示消息幂等 localId
        String eventId = "fo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        Date now = new Date();
        OpenWebhookOutbox row = new OpenWebhookOutbox();
        row.setEventId(eventId);
        row.setClientId(CLIENT_IM_FRIEND);
        row.setConvKey(StrUtil.nullToEmpty(payload.getConvKey()));
        row.setUserId(payload.getActorId());
        row.setEventType(eventType);
        row.setPayloadJson(JSON.toJSONString(payload));
        row.setStatus(OpenWebhookOutbox.STATUS_PENDING);
        row.setRetryCount(0);
        row.setNextRetryAt(now);
        row.setClaimToken("");
        row.setLeaseUntil(null);
        row.setLastError("");
        row.setCreatedTime(now);
        row.setUpdatedTime(now);
        outboxMapper.insert(row);
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateOutboxEvent("enqueued");
        }

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    triggerAsyncDeliver(row);
                }
            });
        } else {
            triggerAsyncDeliver(row);
        }
        return row;
    }

    private void triggerAsyncDeliver(OpenWebhookOutbox row) {
        try {
            deliveryExecutor.execute(() -> claimAndDeliver(row));
        } catch (RejectedExecutionException e) {
            log.warn("内部 Outbox 异步队列已满，交由定时扫描恢复, eventId={}", row.getEventId());
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void scheduledPoll() {
        Date now = new Date();
        int reclaimed = outboxMapper.reclaimExpired(now);
        if (reclaimed > 0) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateOutboxEvent("reclaimed");
            }
            log.warn("回收 {} 条过期租约的 Outbox 记录", reclaimed);
        }
        List<OpenWebhookOutbox> pending = outboxMapper.selectList(
                new LambdaQueryWrapper<OpenWebhookOutbox>()
                        .eq(OpenWebhookOutbox::getClientId, CLIENT_IM_FRIEND)
                        .eq(OpenWebhookOutbox::getStatus, OpenWebhookOutbox.STATUS_PENDING)
                        .le(OpenWebhookOutbox::getNextRetryAt, now)
                        .orderByAsc(OpenWebhookOutbox::getId)
                        .last("LIMIT 100")
        );
        if (pending == null || pending.isEmpty()) {
            return;
        }
        Set<String> blockedConvs = new HashSet<>();
        for (OpenWebhookOutbox row : pending) {
            FriendOutboxPayload payload = parsePayload(row);
            String convKey = StrUtil.isNotBlank(row.getConvKey())
                    ? row.getConvKey() : (payload != null ? payload.getConvKey() : null);
            if (StrUtil.isNotBlank(convKey) && blockedConvs.contains(convKey)) {
                continue;
            }
            boolean ok = claimAndDeliver(row);
            if (!ok && StrUtil.isNotBlank(convKey)) {
                blockedConvs.add(convKey);
            }
        }
    }

    /**
     * P1-07：在数据库侧按 (client_id, conv_key) 原子校验无更早未完成事件后执行 CAS 抢占与幂等投递，
     * 即使其他会话积压超过任意条数也不会破坏同一好友对的 ADD/DEL 顺序。
     *
     * @return true 表示成功处理完成（或已被其他实例安全处理）；false 表示因前置事件未完成或投递失败需后续重试
     */
    boolean claimAndDeliver(OpenWebhookOutbox row) {
        if (row == null || row.getId() == null) {
            return true;
        }
        FriendOutboxPayload payload = parsePayload(row);
        if (payload == null) {
            return true;
        }
        String convKey = StrUtil.isNotBlank(row.getConvKey())
                ? row.getConvKey() : StrUtil.nullToEmpty(payload.getConvKey());
        Date now = new Date();
        Date leaseUntil = new Date(now.getTime() + leaseSeconds * 1000L);
        String claimToken = UUID.randomUUID().toString().replace("-", "");
        int claimed = StrUtil.isNotBlank(convKey)
                ? outboxMapper.claimOrderedByConv(row.getId(), CLIENT_IM_FRIEND, convKey, claimToken, now, leaseUntil)
                : outboxMapper.claim(row.getId(), claimToken, now, leaseUntil);
        if (claimed == 0) {
            // 区分“被同会话更早未完成事件阻塞”与“已被其他实例抢占/完成”
            if (StrUtil.isNotBlank(convKey)
                    && outboxMapper.countEarlierUnfinishedByConv(CLIENT_IM_FRIEND, convKey, row.getId()) > 0) {
                return false;
            }
            return true;
        }
        try {
            if (EVENT_FRIEND_ADDED.equals(row.getEventType())) {
                deliverFriendAdded(row, payload);
            } else if (EVENT_FRIEND_DELETED.equals(row.getEventType())) {
                deliverFriendDeleted(row, payload);
            } else {
                log.warn("未知内部 Outbox 事件类型: eventId={}, type={}", row.getEventId(), row.getEventType());
            }
            outboxMapper.markSent(row.getId(), claimToken, new Date());
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateOutboxEvent("sent");
            }
            return true;
        } catch (Exception e) {
            finalizeFailure(row, claimToken, e.getMessage());
            return false;
        }
    }

    private void deliverFriendAdded(OpenWebhookOutbox row, FriendOutboxPayload p) {
        String routeKey = RouteKeyUtil.privateRouteKey(p.getActorId(), p.getTargetId());
        Long actorVer = p.getActorVersion() != null ? p.getActorVersion() : p.getFriendVersion();
        Long targetVer = p.getTargetVersion() != null ? p.getTargetVersion() : p.getFriendVersion();
        if (p.getFriendForActor() != null) {
            if (p.getFriendForActor().getVersion() == null && actorVer != null) {
                p.getFriendForActor().setVersion(actorVer);
            }
            pushFriendState(p.getTargetId(), p.getActorId(), MessageType.FRIEND_NEW,
                    JSON.toJSONString(p.getFriendForActor()), routeKey, row.getEventId());
        }
        if (p.getFriendForTarget() != null) {
            if (p.getFriendForTarget().getVersion() == null && targetVer != null) {
                p.getFriendForTarget().setVersion(targetVer);
            }
            pushFriendState(p.getActorId(), p.getTargetId(), MessageType.FRIEND_NEW,
                    JSON.toJSONString(p.getFriendForTarget()), routeKey, row.getEventId());
        }
        PrivateMessageVO tipVo = saveTipMessageIdempotent(
                row.getEventId(), p.getActorId(), p.getTargetId(), p.getConvKey(), "你们已成为好友，现在可以开始聊天了");
        Integer actorTerminal = p.getActorTerminal() != null ? p.getActorTerminal() : IMTerminalType.UNKNOW.code();
        IMPrivateMessage<PrivateMessageVO> toTarget = new IMPrivateMessage<>();
        toTarget.setSender(new IMUserInfo(p.getActorId(), actorTerminal));
        toTarget.setRecvId(p.getTargetId());
        toTarget.setSendToSelf(false);
        toTarget.setSendResult(true);
        toTarget.setRouteKey(routeKey);
        toTarget.setData(tipVo);
        imClient.sendPrivateMessage(toTarget);

        IMPrivateMessage<PrivateMessageVO> toActor = new IMPrivateMessage<>();
        toActor.setSender(new IMUserInfo(p.getActorId(), actorTerminal));
        toActor.setRecvId(p.getActorId());
        toActor.setSendToSelf(false);
        toActor.setSendResult(false);
        toActor.setRouteKey(routeKey);
        toActor.setData(tipVo);
        imClient.sendPrivateMessage(toActor);
        markTipPublished(p.getConvKey(), p.getActorId(), row.getEventId());
    }

    private void deliverFriendDeleted(OpenWebhookOutbox row, FriendOutboxPayload p) {
        String routeKey = RouteKeyUtil.privateRouteKey(p.getActorId(), p.getTargetId());
        // P2-R01：两个方向分别携带各自好友记录的独立版本号，避免客户端用错误方向版本推进拉取游标
        Long actorVer = p.getActorVersion() != null ? p.getActorVersion() : p.getFriendVersion();
        Long targetVer = p.getTargetVersion() != null ? p.getTargetVersion() : p.getFriendVersion();
        java.util.Map<String, Object> delMetaForActor = new java.util.LinkedHashMap<>();
        delMetaForActor.put("eventId", row.getEventId());
        if (actorVer != null) {
            delMetaForActor.put("version", actorVer);
        }
        java.util.Map<String, Object> delMetaForTarget = new java.util.LinkedHashMap<>();
        delMetaForTarget.put("eventId", row.getEventId());
        if (targetVer != null) {
            delMetaForTarget.put("version", targetVer);
        }
        pushFriendState(p.getTargetId(), p.getActorId(), MessageType.FRIEND_DEL,
                JSON.toJSONString(delMetaForActor), routeKey, row.getEventId());
        pushFriendState(p.getActorId(), p.getTargetId(), MessageType.FRIEND_DEL,
                JSON.toJSONString(delMetaForTarget), routeKey, row.getEventId());

        // 修复原 sendDelTipMessage 误设 sender=(friendId, UNKNOW) 且 sendToSelf=true 导致对端双推缺陷
        PrivateMessageVO tipVo = saveTipMessageIdempotent(
                row.getEventId(), p.getActorId(), p.getTargetId(), p.getConvKey(), "你们的好友关系已被解除");
        Integer actorTerminal = p.getActorTerminal() != null ? p.getActorTerminal() : IMTerminalType.UNKNOW.code();
        IMPrivateMessage<PrivateMessageVO> toTarget = new IMPrivateMessage<>();
        toTarget.setSender(new IMUserInfo(p.getActorId(), actorTerminal));
        toTarget.setRecvId(p.getTargetId());
        toTarget.setSendToSelf(false);
        toTarget.setSendResult(false);
        toTarget.setRouteKey(routeKey);
        toTarget.setData(tipVo);
        imClient.sendPrivateMessage(toTarget);
        markTipPublished(p.getConvKey(), p.getActorId(), row.getEventId());

        // 模拟对方向操作者推送在线状态变化
        for (Integer terminal : IMTerminalType.validCodes()) {
            UserOnlineVO vo = new UserOnlineVO();
            vo.setUserId(p.getTargetId());
            vo.setTerminal(terminal);
            vo.setOnline(imClient.isOnline(p.getTargetId(), IMTerminalType.fromCode(terminal)));
            PrivateMessageVO msgInfo = new PrivateMessageVO();
            msgInfo.setSendId(p.getTargetId());
            msgInfo.setRecvId(p.getActorId());
            msgInfo.setSendTime(new Date());
            msgInfo.setType(MessageType.FRIEND_ONLINE.code());
            msgInfo.setContent(JSON.toJSONString(vo));
            IMPrivateMessage<PrivateMessageVO> onlineMsg = new IMPrivateMessage<>();
            onlineMsg.setSender(new IMUserInfo(p.getTargetId(), IMTerminalType.UNKNOW.code()));
            onlineMsg.setRecvId(p.getActorId());
            onlineMsg.setSendToSelf(false);
            onlineMsg.setSendResult(false);
            onlineMsg.setRouteKey(routeKey);
            onlineMsg.setData(msgInfo);
            imClient.sendPrivateMessage(onlineMsg);
        }
    }

    private void pushFriendState(Long sendId, Long recvId, MessageType type, String content,
                                 String routeKey, String eventId) {
        PrivateMessageVO msgInfo = new PrivateMessageVO();
        msgInfo.setLocalId(eventId);
        msgInfo.setSendId(sendId);
        msgInfo.setRecvId(recvId);
        msgInfo.setSendTime(new Date());
        msgInfo.setType(type.code());
        if (content != null) {
            msgInfo.setContent(content);
        }
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(sendId, IMTerminalType.UNKNOW.code()));
        sendMessage.setRecvId(recvId);
        sendMessage.setSendToSelf(false);
        sendMessage.setSendResult(false);
        sendMessage.setRouteKey(routeKey);
        sendMessage.setData(msgInfo);
        imClient.sendPrivateMessage(sendMessage);
    }

    /**
     * P1-08 & P2-R02：使用固定 localId (= eventId) 复用原子发号、暂存与幂等登记；
     * 当 24 小时 Redis 幂等键过期后重放时，回查 Redis 暂存、MySQL 主表与归档表，确保同一事件绝不重复发号。
     */
    private PrivateMessageVO saveTipMessageIdempotent(String eventId, Long sendId, Long recvId,
                                                      String convKey, String content) {
        String idempKey = PrivateMessageBatchStore.buildIdempotencyKey(convKey, sendId, eventId);
        PrivateMessage message = new PrivateMessage();
        message.setLocalId(eventId);
        message.setSendId(sendId);
        message.setRecvId(recvId);
        message.setConvKey(convKey);
        message.setContent(content);
        message.setSendTime(new Date());
        message.setStatus(MessageStatus.PENDING.code());
        message.setType(MessageType.TIP_TEXT.code());

        PrivateMessageBatchStore.IdempotencyRecord existing = batchStore != null
                ? batchStore.findIdempotencyRecord(idempKey) : null;
        if (existing != null) {
            message.setId(existing.id());
            message.setSeqNo(existing.seqNo());
            message.setSendTime(new Date(existing.sendTimeMs()));
            return BeanUtils.copyProperties(message, PrivateMessageVO.class);
        }
        // P2-R02 & P4-FIX3-04(P2-02)：Redis 幂等缓存失效时，走统一三态回查（Pending/DLQ/主表/归档）
        PrivateMessageBatchStore.ExistingMessageLookupResult lookup = privateMessageService.lookupExistingByLocalId(
                convKey, sendId, recvId, eventId, MessageType.TIP_TEXT.code());
        if (lookup != null && lookup.status() == PrivateMessageBatchStore.LookupStatus.INDETERMINATE) {
            throw new IllegalStateException("好友提示长期幂等回查未完成，保留 Outbox 重试: " + lookup.errorReason());
        }
        if (lookup != null && lookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND
                && lookup.message() != null && lookup.message().getId() != null) {
            PrivateMessage persisted = lookup.message();
            long sendTimeMs = persisted.getSendTime() != null
                    ? persisted.getSendTime().getTime() : System.currentTimeMillis();
            long seqNo = persisted.getSeqNo() != null ? persisted.getSeqNo() : 0L;
            message.setId(persisted.getId());
            message.setSeqNo(seqNo);
            message.setSendTime(new Date(sendTimeMs));
            if (batchStore != null) {
                boolean safePublished = !lookup.fromUnpublishedStaging()
                        && !batchStore.hasPendingOrDlqDelivery(persisted.getId());
                batchStore.saveIdempotencyRecordIfAbsent(
                        idempKey,
                        new PrivateMessageBatchStore.IdempotencyRecord(persisted.getId(), seqNo, sendTimeMs, "", safePublished),
                        86400L);
            }
            return BeanUtils.copyProperties(message, PrivateMessageVO.class);
        }
        boolean created = privateMessageService.saveMessageIdempotent(message, idempKey, 86400L);
        if (!created && message.getId() == null) {
            PrivateMessageBatchStore.IdempotencyRecord race = batchStore != null
                    ? batchStore.findIdempotencyRecord(idempKey) : null;
            if (race != null) {
                message.setId(race.id());
                message.setSeqNo(race.seqNo());
                message.setSendTime(new Date(race.sendTimeMs()));
            } else {
                PrivateMessageBatchStore.ExistingMessageLookupResult fallback = privateMessageService.lookupExistingByLocalId(
                        convKey, sendId, recvId, eventId, MessageType.TIP_TEXT.code());
                if (fallback != null && fallback.status() == PrivateMessageBatchStore.LookupStatus.FOUND
                        && fallback.message() != null && fallback.message().getId() != null) {
                    message.setId(fallback.message().getId());
                    message.setSeqNo(fallback.message().getSeqNo());
                    message.setSendTime(fallback.message().getSendTime());
                } else {
                    throw new IllegalStateException("好友提示未能确认原消息身份，保留 Outbox 重试: eventId=" + eventId);
                }
            }
        }
        return BeanUtils.copyProperties(message, PrivateMessageVO.class);
    }

    private void markTipPublished(String convKey, Long actorId, String eventId) {
        if (batchStore != null && StrUtil.isNotBlank(convKey) && actorId != null && StrUtil.isNotBlank(eventId)) {
            batchStore.markIdempotentPublished(PrivateMessageBatchStore.buildIdempotencyKey(convKey, actorId, eventId));
        }
    }

    private void finalizeFailure(OpenWebhookOutbox row, String claimToken, String err) {
        int nextRetry = (row.getRetryCount() == null ? 0 : row.getRetryCount()) + 1;
        String truncatedErr = StrUtil.sub(StrUtil.nullToEmpty(err), 0, 500);
        Date now = new Date();
        if (nextRetry >= maxRetries) {
            outboxMapper.markDead(row.getId(), claimToken, nextRetry, truncatedErr, now);
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateOutboxEvent("dead");
            }
            log.error("内部好友 Outbox 重试耗尽转死信: id={}, eventId={}, err={}", row.getId(), row.getEventId(), truncatedErr);
        } else {
            long backoffMs = (1L << Math.min(nextRetry - 1, 5)) * BASE_BACKOFF_MS;
            Date nextRetryAt = new Date(now.getTime() + backoffMs);
            outboxMapper.markRetry(row.getId(), claimToken, nextRetry, nextRetryAt, truncatedErr, now);
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateOutboxEvent("retry");
            }
            log.warn("内部好友 Outbox 投递失败将重试: id={}, eventId={}, retry={}, nextRetryMs={}, err={}",
                    row.getId(), row.getEventId(), nextRetry, backoffMs, truncatedErr);
        }
    }

    private FriendOutboxPayload parsePayload(OpenWebhookOutbox row) {
        if (row == null || StrUtil.isBlank(row.getPayloadJson())) {
            return null;
        }
        try {
            return JSON.parseObject(row.getPayloadJson(), FriendOutboxPayload.class);
        } catch (Exception e) {
            log.error("解析内部 Outbox 载荷失败, id={}, eventId={}", row.getId(), row.getEventId(), e);
            return null;
        }
    }
}
