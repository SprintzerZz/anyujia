package com.bx.implatform.service.impl;

import com.bx.implatform.bench.BenchRuntimeConfig;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.util.RateLimiter;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.RouteKeyUtil;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.ChatDeleteDTO;
import com.bx.implatform.dto.MessageDeleteDTO;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.dto.PrivateMessageHistoryDTO;
import com.bx.implatform.dto.PrivateMessageSyncDTO;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.ConvUtil;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.util.SeqRangeUtil;
import com.bx.implatform.vo.MessageSyncVO;
import com.bx.implatform.vo.PrivateMessageVO;
import com.bx.implatform.vo.SeqRangeVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.time.DateUtils;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PrivateMessageServiceImpl extends ServiceImpl<PrivateMessageMapper, PrivateMessage>
        implements PrivateMessageService {

    private final FriendService friendService;
    private final IMClient imClient;
    private final MessageDeletionService messageDeletionService;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final RedisTemplate<String, Object> redisTemplate;
    private final RedissonClient redissonClient;
    private final PrivateMessageBatchStore batchStore;
    private final ReadPositionStore readPositionStore;
    private final BlacklistService blacklistService;
    private final RateLimiter rateLimiter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MessageObservabilityMetrics observabilityMetrics;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PrivateDeliveryCompensationService compensationService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeliveryAckTracker deliveryAckTracker;

    @Value("${im.message.private-idempotency.enabled:true}")
    private boolean privateIdempotencyEnabled = true;

    @Value("${im.message.private-idempotency.ttl-seconds:86400}")
    private long privateIdempotencyTtlSeconds = 86400L;

    @Value("${im.message.private-idempotency.db-fallback:false}")
    private boolean privateIdempotencyDbFallback = false;

    @Value("${im.message.private-receipt.window-enabled:true}")
    private boolean privateReceiptWindowEnabled = false;

    void setPrivateReceiptWindowEnabled(boolean enabled) {
        this.privateReceiptWindowEnabled = enabled;
    }

    void setCompensationService(PrivateDeliveryCompensationService compensationService) {
        this.compensationService = compensationService;
        if (this.compensationService != null) {
            this.compensationService.setRecalledChecker(this::isMessageRecalled);
        }
    }

    void setDeliveryAckTracker(DeliveryAckTracker deliveryAckTracker) {
        this.deliveryAckTracker = deliveryAckTracker;
    }

    void setPrivateIdempotencyConfig(boolean enabled, long ttlSeconds, boolean dbFallback) {
        this.privateIdempotencyEnabled = enabled;
        this.privateIdempotencyTtlSeconds = Math.max(60L, ttlSeconds);
        this.privateIdempotencyDbFallback = dbFallback;
    }

    @jakarta.annotation.PostConstruct
    void registerStoreMetrics() {
        if (compensationService != null) {
            compensationService.setRecalledChecker(this::isMessageRecalled);
        }
        if (observabilityMetrics != null && batchStore != null) {
            observabilityMetrics.registerStoreGauge(
                    "im.private.store.pending.count",
                    "Pending private messages in Redis staging awaiting MySQL batch flush",
                    batchStore,
                    PrivateMessageBatchStore::getPendingCount);
            observabilityMetrics.registerStoreGauge(
                    "im.private.store.oldest.age.ms",
                    "Age in milliseconds of the oldest staged private message",
                    batchStore,
                    PrivateMessageBatchStore::getOldestPendingAgeMs);
            observabilityMetrics.registerStoreGauge(
                    "im.private.store.flush.consecutive.failures",
                    "Consecutive batch flush failures for private message staging store",
                    batchStore,
                    PrivateMessageBatchStore::getConsecutiveFlushFailures);
            observabilityMetrics.registerStoreGauge(
                    "im.private.store.dlq.count",
                    "Isolated poison private messages in DLQ awaiting replay",
                    batchStore,
                    PrivateMessageBatchStore::getDlqCount);
            observabilityMetrics.registerStoreGauge(
                    "im.private.batch.worker.utilization",
                    "Private batch flush worker busy utilization ratio (0..1)",
                    batchStore,
                    PrivateMessageBatchStore::getWorkerUtilization);
            if (readPositionStore != null) {
                observabilityMetrics.registerStoreGauge(
                        "im.private.read.dirty.size",
                        "Pending dirty private read position directions awaiting DB flush",
                        readPositionStore,
                        ReadPositionStore::getPrivateDirtySize);
            }
        }
    }

    void setObservabilityMetrics(MessageObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    private void recordSendStage(String stage, long nanos) {
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateSendStage(stage, nanos);
        }
    }

    @Override
    public PrivateMessageVO sendMessage(PrivateMessageDTO dto) {
        long tTotalStart = System.nanoTime();
        long tStage = tTotalStart;
        validMessage(dto);
        UserSession session = SessionContext.getSession();
        Boolean isFriends = friendService.isFriend(session.getUserId(), dto.getRecvId());
        if (Boolean.FALSE.equals(isFriends)) {
            throw new GlobalException("您已不是对方好友，无法发送消息");
        }
        blacklistService.checkInteraction(session.getUserId(), dto.getRecvId(), "消息已被对方拒收");
        // 保存消息
        PrivateMessage message = BeanUtils.copyProperties(dto, PrivateMessage.class);
        if (message.getRefHouseId() != null && message.getRefHouseId() <= 0) {
            message.setRefHouseId(null);
        }
        message.setConvKey(ConvUtil.buildConvKey(session.getUserId(), dto.getRecvId()));
        message.setSendId(session.getUserId());
        message.setStatus(MessageStatus.PENDING.code());
        message.setSendTime(new Date());
        // 过滤内容中的敏感词
        if (MessageType.TEXT.code().equals(dto.getType())) {
            message.setContent(sensitiveFilterUtil.filter(dto.getContent()));
        }
        recordSendStage("validate_auth", System.nanoTime() - tStage);

        boolean useIdempotency = privateIdempotencyEnabled && StrUtil.isNotBlank(dto.getLocalId());
        String idempKey = useIdempotency
                ? PrivateMessageBatchStore.buildIdempotencyKey(message.getConvKey(), session.getUserId(), message.getLocalId())
                : null;
        String contentHash = useIdempotency ? computePayloadHash(message) : null;

        // 1. P4-04 先查幂等映射：重复请求不消耗新序号与限流额度；若首次投递尚未确认则沿用原身份补发
        tStage = System.nanoTime();
        if (useIdempotency) {
            PrivateMessageBatchStore.IdempotencyRecord existing = lookupExistingIdempotent(
                    idempKey, message.getConvKey(), session.getUserId(), message.getLocalId());
            if (existing != null) {
                recordSendStage("idempotency", System.nanoTime() - tStage);
                PrivateMessageVO hitVo = handleIdempotentHit(existing, idempKey, contentHash, message, session);
                recordSendStage("total", System.nanoTime() - tTotalStart);
                return hitVo;
            }
        }
        recordSendStage("idempotency", System.nanoTime() - tStage);

        // 2. 确认为新消息后再申请限流预算（严格在分配 seqNo 前执行）
        tStage = System.nanoTime();
        rateLimiter.checkPrivateMessage(session.getUserId());
        recordSendStage("rate_limit", System.nanoTime() - tStage);

        // 3. P4-04 + P4-07 原子分配 id/seqNo、写待落库暂存、写幂等键，并同步原子写入独立待投递载荷与初始租约
        String routeKey = RouteKeyUtil.privateRouteKeyFromConvKey(message.getConvKey());
        IMUserInfo senderInfo = new IMUserInfo(session.getUserId(), session.getTerminal());
        PrivateDeliveryCompensationService.PendingPrivateDeliveryTask deliveryTask = null;
        String claimToken = null;
        tStage = System.nanoTime();
        if (useIdempotency || compensationService != null) {
            String convKey = message.getConvKey();
            String seqKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, convKey);
            String maxIdKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, convKey);
            long leaseUntilMs = 0L;
            String leaseValue = "";
            if (compensationService != null) {
                PrivateMessageVO preVo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
                long nowMs = System.currentTimeMillis();
                claimToken = compensationService.newClaimToken();
                leaseUntilMs = nowMs + compensationService.getLeaseDurationMs();
                leaseValue = claimToken + "|" + leaseUntilMs + "|" + compensationService.getInstanceId();
                deliveryTask = new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                        null, null, convKey, routeKey, senderInfo, message.getRecvId(),
                        IMTerminalType.validCodes(), true, true, preVo, idempKey,
                        null, null, 0, nowMs);
            }
            boolean created = batchStore.enqueueNewIdempotentWithDelivery(
                    message, seqKey, maxIdKey,
                    TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                    idempKey, contentHash, privateIdempotencyTtlSeconds,
                    deliveryTask, leaseUntilMs, leaseValue,
                    () -> initSeqNo(convKey, seqKey));
            if (!created) {
                // 并发重入命中 Lua 原子去重：读取权威身份，绝不分配第二个 seqNo
                PrivateMessageBatchStore.IdempotencyRecord concurrent = batchStore.findIdempotencyRecord(idempKey);
                if (concurrent == null) {
                    throw new GlobalException("消息正在提交中，请稍后重试");
                }
                recordSendStage("redis_enqueue", System.nanoTime() - tStage);
                PrivateMessageVO raceVo = handleIdempotentHit(concurrent, idempKey, contentHash, message, session);
                recordSendStage("total", System.nanoTime() - tTotalStart);
                return raceVo;
            }
        } else {
            saveMessage(message);
        }
        recordSendStage("redis_enqueue", System.nanoTime() - tStage);

        BenchRuntimeConfig.maybeDelayBeforeKafka();
        // 4. 推送消息（按节点与多端同步独立投递；仅在 Broker 全部确认后才清理待投递任务与标记 published=1）
        tStage = System.nanoTime();
        PrivateMessageVO vo = dispatchPrivateMessage(message, session, routeKey, idempKey, deliveryTask, claimToken);
        recordSendStage("kafka_publish", System.nanoTime() - tStage);
        recordSendStage("total", System.nanoTime() - tTotalStart);
        log.debug("发送私聊消息,发送id:{},接收id:{}", session.getUserId(), dto.getRecvId());
        return vo;
    }

    private PrivateMessageBatchStore.IdempotencyRecord lookupExistingIdempotent(
            String idempKey, String convKey, Long sendId, String localId) {
        PrivateMessageBatchStore.IdempotencyRecord cached = batchStore.findIdempotencyRecord(idempKey);
        if (cached != null) {
            return cached;
        }
        if (!privateIdempotencyDbFallback) {
            return null;
        }
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(PrivateMessage::getConvKey, convKey)
                .eq(PrivateMessage::getSendId, sendId)
                .eq(PrivateMessage::getLocalId, localId)
                .orderByDesc(PrivateMessage::getId)
                .last("limit 1");
        PrivateMessage persisted = this.getOne(wrapper);
        if (persisted == null) {
            return null;
        }
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateIdempotencyHit("db_fallback");
        }
        String persistedHash = computePayloadHash(persisted);
        long sendTimeMs = persisted.getSendTime() != null ? persisted.getSendTime().getTime() : System.currentTimeMillis();
        PrivateMessageBatchStore.IdempotencyRecord record = new PrivateMessageBatchStore.IdempotencyRecord(
                persisted.getId(), persisted.getSeqNo(), sendTimeMs, persistedHash, true);
        batchStore.saveIdempotencyRecordIfAbsent(idempKey, record, privateIdempotencyTtlSeconds);
        return record;
    }

    private PrivateMessageVO handleIdempotentHit(PrivateMessageBatchStore.IdempotencyRecord existing,
                                                 String idempKey,
                                                 String requestHash,
                                                 PrivateMessage candidate,
                                                 UserSession session) {
        if (StrUtil.isNotBlank(existing.contentHash()) && !existing.contentHash().equals(requestHash)) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateIdempotencyHit("conflict");
            }
            throw new GlobalException("重复的localId且消息内容不一致");
        }
        candidate.setId(existing.id());
        candidate.setSeqNo(existing.seqNo());
        candidate.setSendTime(new Date(existing.sendTimeMs()));
        PrivateMessageVO vo = BeanUtils.copyProperties(candidate, PrivateMessageVO.class);
        if (existing.published()) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateIdempotencyHit("published");
            }
            log.debug("命中私聊消息幂等缓存(已发布), sendId:{}, convKey:{}, localId:{}, id:{}, seqNo:{}",
                    session.getUserId(), candidate.getConvKey(), candidate.getLocalId(), existing.id(), existing.seqNo());
            return vo;
        }
        if (compensationService != null) {
            // P1-02：禁止绕过待投递租约直接重复发布；仅当原任务租约已过期时走统一 Lua 抢占并按剩余失败目标投递
            PrivateDeliveryCompensationService.ClaimOutcome outcome =
                    compensationService.tryClaimAndDispatchExpired(existing.id(), System.currentTimeMillis());
            if (observabilityMetrics != null) {
                observabilityMetrics.recordPrivateIdempotencyHit(
                        outcome == PrivateDeliveryCompensationService.ClaimOutcome.CLAIMED ? "republish" : "in_flight");
            }
            log.info("命中私聊消息幂等缓存(未发布, outcome={}), sendId:{}, convKey:{}, localId:{}, id:{}, seqNo:{}",
                    outcome, session.getUserId(), candidate.getConvKey(), candidate.getLocalId(),
                    existing.id(), existing.seqNo());
            return vo;
        }
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateIdempotencyHit("republish");
        }
        log.info("命中私聊消息幂等缓存(补发投递), sendId:{}, convKey:{}, localId:{}, id:{}, seqNo:{}",
                session.getUserId(), candidate.getConvKey(), candidate.getLocalId(), existing.id(), existing.seqNo());
        String routeKey = RouteKeyUtil.privateRouteKeyFromConvKey(candidate.getConvKey());
        return dispatchPrivateMessage(candidate, session, routeKey, idempKey, null, null);
    }

    boolean isMessageRecalled(Long messageId) {
        if (messageId == null) {
            return false;
        }
        PrivateMessage staged = batchStore.findPending(messageId);
        if (staged != null) {
            return MessageStatus.RECALL.code().equals(staged.getStatus());
        }
        PrivateMessage persisted = this.getById(messageId);
        return persisted != null && MessageStatus.RECALL.code().equals(persisted.getStatus());
    }

    private PrivateMessageVO dispatchPrivateMessage(PrivateMessage message,
                                                    UserSession session,
                                                    String routeKey,
                                                    String idempKey,
                                                    PrivateDeliveryCompensationService.PendingPrivateDeliveryTask deliveryTask,
                                                    String claimToken) {
        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvId(vo.getRecvId());
        sendMessage.setSendToSelf(true);
        sendMessage.setData(vo);
        sendMessage.setSendResult(true);
        sendMessage.setRouteKey(routeKey);

        if (compensationService != null) {
            // P1-R04：首发与撤回通知与后台补偿共享发送前租约/撤回校验；租约失效、已撤回或校验异常立即停止发送
            if (deliveryTask != null && StrUtil.isNotBlank(claimToken)) {
                if (!compensationService.verifyAndRenewLeaseBeforeSend(message.getId(), claimToken)) {
                    return vo;
                }
            }
            PrivateDispatchReport report = imClient.sendPrivateMessageWithReport(sendMessage);
            if (report != null) {
                long writeNowMs = compensationService.currentTimeMs();
                if (report.hasFailures()) {
                    if (deliveryTask != null) {
                        deliveryTask.setData(vo);
                        compensationService.recordPartialFailure(deliveryTask, claimToken, report, writeNowMs);
                    }
                    return vo;
                }
                BenchRuntimeConfig.maybeDelayBeforeDeliveryCleanup();
                if (deliveryTask != null) {
                    compensationService.completeDelivery(message.getId(), claimToken, idempKey,
                            compensationService.currentTimeMs());
                } else if (idempKey != null) {
                    batchStore.markIdempotentPublished(idempKey);
                }
                return vo;
            }
        }
        imClient.sendPrivateMessage(sendMessage);
        if (idempKey != null) {
            batchStore.markIdempotentPublished(idempKey);
        }
        return vo;
    }

    static String computePayloadHash(PrivateMessage message) {
        String raw = Objects.toString(message.getRecvId(), "")
                + "\0" + Objects.toString(message.getType(), "")
                + "\0" + Objects.toString(message.getContent(), "")
                + "\0" + Objects.toString(message.getRefHouseId(), "");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static final long RECALL_RECOVERY_DELAY_MS = 5000L;
    private static final long RECALL_RECOVERY_ABANDON_MS = 5000L;

    @lombok.Data
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    static class RecallRecoveryTask {
        private Long originalMsgId;
        private String convKey;
        private Long sendId;
        private Integer senderTerminal;
        private Long recvId;
        private String recallLocalId;
        private String recallTip;
        private long createdAtMs;
    }

    @Override
    public PrivateMessageVO recallMessage(Long id) {
        UserSession session = SessionContext.getSession();
        PrivateMessage recallMessage = this.getById(id);
        if (recallMessage == null) {
            recallMessage = batchStore.findPending(id);
        }
        if (Objects.isNull(recallMessage)) {
            throw new GlobalException("消息不存在");
        }
        if (!recallMessage.getSendId().equals(session.getUserId())) {
            throw new GlobalException("这条消息不是由您发送,无法撤回");
        }
        boolean alreadyRecalled = MessageStatus.RECALL.code().equals(recallMessage.getStatus());
        // P1-R03：首次撤回严格校验时限；已授权撤回的恢复请求不再因超时拒绝
        if (!alreadyRecalled && System.currentTimeMillis() - recallMessage.getSendTime()
                .getTime() > IMConstant.ALLOW_RECALL_SECOND * 1000) {
            throw new GlobalException("消息已发送超过5分钟，无法撤回");
        }
        String recallTip = String.format("%s 撤回了一条消息", session.getNickName());
        String recallLocalId = "recall_" + id;
        long nowMs = System.currentTimeMillis();
        // P1-R03：在不可逆的状态更新前登记可扫描恢复意图（Redis/MySQL 分步失败均可重入恢复）
        RecallRecoveryTask recoveryTask = new RecallRecoveryTask(
                id, recallMessage.getConvKey(), session.getUserId(), session.getTerminal(),
                recallMessage.getRecvId(), recallLocalId, recallTip, nowMs);
        batchStore.registerRecallRecoveryIntent(id, JSON.toJSONString(recoveryTask), nowMs + RECALL_RECOVERY_DELAY_MS);

        LambdaUpdateWrapper<PrivateMessage> recallUpdate = Wrappers.lambdaUpdate();
        recallUpdate.eq(PrivateMessage::getId, id)
                .ne(PrivateMessage::getStatus, MessageStatus.RECALL.code())
                .set(PrivateMessage::getStatus, MessageStatus.RECALL.code());
        if (!alreadyRecalled) {
            // A committed batch may still be in Redis if its acknowledgement failed.
            // Conditionally update both copies; on concurrent lose, verify whether original is actually RECALL.
            boolean stagedUpdated = batchStore.updatePendingStatusIfNot(id, MessageStatus.RECALL.code());
            boolean dbUpdated = this.update(recallUpdate);
            if (!stagedUpdated && !dbUpdated) {
                if (!isMessageRecalled(id)) {
                    batchStore.completeRecallRecovery(id);
                    return buildExistingRecallVo(recallMessage, recallTip);
                }
            }
            recallMessage.setStatus(MessageStatus.RECALL.code());
        } else {
            // 已撤回重入：幂等收敛 Redis 暂存与 MySQL 状态，防止上次在两步之间中断
            batchStore.updatePendingStatusIfNot(id, MessageStatus.RECALL.code());
            try {
                if (this.baseMapper != null) {
                    this.update(recallUpdate);
                }
            } catch (Exception e) {
                log.debug("已撤回消息 MySQL 状态幂等收敛跳过, id={}, err={}", id, e.getMessage());
            }
        }
        return ensureRecallNoticeAndCleanup(recallMessage, session, recallTip);
    }

    /**
     * P1-R03：幂等取消原消息待投递/死信/ACK，并核查或补建唯一撤回通知（recall_{originalId}）。
     * 若撤回通知已存在则复用原 ID 与序号；若缺失则重新入队并接入统一补偿链路；仅在通知可靠登记后清理恢复意图。
     */
    private PrivateMessageVO ensureRecallNoticeAndCleanup(PrivateMessage recallMessage,
                                                          UserSession session,
                                                          String recallTip) {
        Long id = recallMessage.getId();
        // P1-04：幂等取消原消息尚未投递或已入死信的补偿任务并写入撤回标记，阻止旧 Worker 重推正文或离线预览
        if (compensationService != null) {
            compensationService.cancelForRecall(id);
        }
        if (deliveryAckTracker != null) {
            deliveryAckTracker.cancelMessage(id, recallMessage.getRecvId());
        }
        String convKey = recallMessage.getConvKey();
        String recallLocalId = "recall_" + id;
        PrivateMessage message = new PrivateMessage();
        message.setLocalId(recallLocalId);
        message.setConvKey(convKey);
        message.setSendId(session.getUserId());
        message.setStatus(MessageStatus.PENDING.code());
        message.setSendTime(new Date());
        message.setRecvId(recallMessage.getRecvId());
        message.setType(MessageType.RECALL.code());
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.put("id", id);
        contentMap.put("tip", recallTip);
        message.setContent(JSON.toJSONString(contentMap));
        String routeKey = RouteKeyUtil.privateRouteKeyFromConvKey(convKey);
        String recallIdempKey = PrivateMessageBatchStore.buildIdempotencyKey(convKey, session.getUserId(), recallLocalId);

        // 1. 优先复用已存在的撤回通知身份（Redis 幂等缓存 -> Pending -> DLQ -> MySQL 主表 -> 归档表）
        RecallNoticeLookup existingLookup = findExistingRecallNoticeVo(
                id, convKey, session.getUserId(), recallLocalId, recallIdempKey, message);
        if (existingLookup.status() == PrivateMessageBatchStore.LookupStatus.INDETERMINATE) {
            throw new GlobalException("撤回通知回查未完成，请稍后重试");
        }
        if (existingLookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND) {
            if (existingLookup.deliveryRecoverable()) {
                batchStore.completeRecallRecovery(id);
            }
            return existingLookup.vo();
        }

        String lockToken = java.util.UUID.randomUUID().toString();
        boolean locked = batchStore.tryAcquireIdempFallbackLock(recallIdempKey, lockToken, 10_000L);
        if (!locked) {
            throw new GlobalException("撤回通知并发提交中，请稍后重试");
        }
        try {
            // 持锁后复查，防止并发穿透重复发号
            RecallNoticeLookup recheckLookup = findExistingRecallNoticeVo(
                    id, convKey, session.getUserId(), recallLocalId, recallIdempKey, message);
            if (recheckLookup.status() == PrivateMessageBatchStore.LookupStatus.INDETERMINATE) {
                throw new GlobalException("撤回通知回查未完成，请稍后重试");
            }
            if (recheckLookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND) {
                if (recheckLookup.deliveryRecoverable()) {
                    batchStore.completeRecallRecovery(id);
                }
                return recheckLookup.vo();
            }
            if (!batchStore.isIdempFallbackLockOwned(recallIdempKey, lockToken)) {
                throw new GlobalException("撤回通知回查锁所有权已丢失，请稍后重试");
            }

            if (compensationService != null) {
                String seqKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, convKey);
                String maxIdKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, convKey);
                String recallHash = computePayloadHash(message);
                PrivateMessageVO preVo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
                long nowMs = System.currentTimeMillis();
                String claimToken = compensationService.newClaimToken();
                long leaseUntilMs = nowMs + compensationService.getLeaseDurationMs();
                String leaseValue = claimToken + "|" + leaseUntilMs + "|" + compensationService.getInstanceId();
                PrivateDeliveryCompensationService.PendingPrivateDeliveryTask recallTask =
                        new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                                null, null, convKey, routeKey,
                                new IMUserInfo(session.getUserId(), session.getTerminal()),
                                message.getRecvId(), IMTerminalType.validCodes(), true, true, preVo,
                                recallIdempKey, null, null, 0, nowMs);
                boolean created = batchStore.enqueueNewIdempotentWithDelivery(
                        message, seqKey, maxIdKey,
                        TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                        recallIdempKey, recallHash, privateIdempotencyTtlSeconds,
                        recallTask, leaseUntilMs, leaseValue,
                        PrivateMessageBatchStore.idempFallbackLockKey(recallIdempKey), lockToken,
                        () -> initSeqNo(convKey, seqKey));
                if (!created) {
                    RecallNoticeLookup concurrentLookup = findExistingRecallNoticeVo(
                            id, convKey, session.getUserId(), recallLocalId, recallIdempKey, message);
                    if (concurrentLookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND) {
                        if (concurrentLookup.deliveryRecoverable()) {
                            batchStore.completeRecallRecovery(id);
                        }
                        return concurrentLookup.vo();
                    }
                    throw new GlobalException("撤回通知正在提交中，请稍后重试");
                }
                // 通知已可靠暂存并写入独立待投递任务，具备明确通知身份与投递恢复依据后才清理恢复意图
                batchStore.completeRecallRecovery(id);
                BenchRuntimeConfig.maybeDelayBeforeKafka();
                PrivateMessageVO vo = dispatchPrivateMessage(
                        message, session, routeKey, recallIdempKey, recallTask, claimToken);
                log.info("撤回私聊消息，发送id:{},接收id:{}，内容:{}", message.getSendId(), message.getRecvId(),
                        message.getContent());
                return vo;
            }
            // 无补偿服务时的回退路径
            saveMessage(message);
            batchStore.completeRecallRecovery(id);
            BenchRuntimeConfig.maybeDelayBeforeKafka();
            PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
            IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
            sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
            sendMessage.setRecvId(vo.getRecvId());
            sendMessage.setRouteKey(routeKey);
            sendMessage.setData(vo);
            imClient.sendPrivateMessage(sendMessage);
            log.info("撤回私聊消息，发送id:{},接收id:{}，内容:{}", message.getSendId(), message.getRecvId(),
                    message.getContent());
            return vo;
        } finally {
            batchStore.releaseIdempFallbackLock(recallIdempKey, lockToken);
        }
    }

    private record RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus status,
                                      PrivateMessageVO vo,
                                      boolean deliveryRecoverable) {
    }

    private RecallNoticeLookup findExistingRecallNoticeVo(Long originalMsgId,
                                                          String convKey,
                                                          Long sendId,
                                                          String recallLocalId,
                                                          String recallIdempKey,
                                                          PrivateMessage template) {
        PrivateMessageBatchStore.IdempotencyRecord existingRecall = batchStore.findIdempotencyRecord(recallIdempKey);
        if (existingRecall != null) {
            if (existingRecall.id() <= 0 || existingRecall.seqNo() <= 0) {
                log.warn("撤回通知幂等缓存缺少有效 id/seqNo，保守返回 INDETERMINATE: origId={}, record={}",
                        originalMsgId, existingRecall);
                return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
            }
            String expectedHash = computePayloadHash(template);
            if (StrUtil.isNotBlank(existingRecall.contentHash()) && existingRecall.contentHash().equals(expectedHash)) {
                template.setId(existingRecall.id());
                template.setSeqNo(existingRecall.seqNo());
                template.setSendTime(new Date(existingRecall.sendTimeMs()));
                String identityErr = verifyRecallNoticeIdentity(
                        template, originalMsgId, convKey, sendId, template.getRecvId(), recallLocalId);
                if (identityErr != null) {
                    log.warn("撤回通知缓存模板身份校验失败，保守返回 INDETERMINATE: origId={}, reason={}",
                            originalMsgId, identityErr);
                    return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
                }
                boolean recoverable = existingRecall.published() || batchStore.hasPendingOrDlqDelivery(existingRecall.id());
                if (!existingRecall.published() && compensationService != null) {
                    compensationService.tryClaimAndDispatchExpired(existingRecall.id(), System.currentTimeMillis());
                }
                return new RecallNoticeLookup(
                        PrivateMessageBatchStore.LookupStatus.FOUND,
                        BeanUtils.copyProperties(template, PrivateMessageVO.class),
                        recoverable || compensationService == null);
            }
            // P4-FIX4-05 & P4-FIX5-05(P2-03)：缓存命中但 contentHash 为空或不匹配时，不直接信任缓存，穿透查证真实消息身份；
            // 若底层无法证明与缓存同一合法撤回通知（含 id、seqNo、收发双方与原消息 ID），返回 INDETERMINATE 禁止重复发号或误完成。
            PrivateMessageBatchStore.ExistingMessageLookupResult verifyLookup = lookupExistingByLocalId(
                    convKey, sendId, template.getRecvId(), recallLocalId, MessageType.RECALL.code());
            if (verifyLookup.status() != PrivateMessageBatchStore.LookupStatus.FOUND || verifyLookup.message() == null) {
                log.warn("撤回通知缓存哈希不匹配且底层未能验证唯一身份，返回 INDETERMINATE: origId={}, status={}",
                        originalMsgId, verifyLookup.status());
                return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
            }
            PrivateMessage verified = verifyLookup.message();
            String identityErr = verifyRecallNoticeIdentity(
                    verified, originalMsgId, convKey, sendId, template.getRecvId(), recallLocalId);
            if (identityErr != null
                    || !Objects.equals(verified.getId(), existingRecall.id())
                    || !Objects.equals(verified.getSeqNo(), existingRecall.seqNo())) {
                log.warn("撤回通知缓存与底层消息身份冲突，返回 INDETERMINATE: origId={}, cacheId={}, actualId={}, err={}",
                        originalMsgId, existingRecall.id(), verified.getId(), identityErr);
                return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
            }
            boolean hasDeliveryTask = batchStore.hasPendingOrDlqDelivery(verified.getId());
            boolean safePublished = !hasDeliveryTask && !verifyLookup.fromUnpublishedStaging();
            if (!safePublished && hasDeliveryTask && compensationService != null) {
                compensationService.tryClaimAndDispatchExpired(verified.getId(), System.currentTimeMillis());
            }
            return new RecallNoticeLookup(
                    PrivateMessageBatchStore.LookupStatus.FOUND,
                    BeanUtils.copyProperties(verified, PrivateMessageVO.class),
                    safePublished || hasDeliveryTask || compensationService == null);
        }
        PrivateMessageBatchStore.ExistingMessageLookupResult lookup = lookupExistingByLocalId(
                convKey, sendId, template.getRecvId(), recallLocalId, MessageType.RECALL.code());
        if (lookup.status() == PrivateMessageBatchStore.LookupStatus.INDETERMINATE) {
            return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
        }
        if (lookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND && lookup.message() != null) {
            PrivateMessage persisted = lookup.message();
            String identityErr = verifyRecallNoticeIdentity(
                    persisted, originalMsgId, convKey, sendId, template.getRecvId(), recallLocalId);
            if (identityErr != null) {
                // P4-FIX4-05 & P4-FIX5-05(P2-03)：缺字段、缺正序号、JSON 损坏/非法类型或身份冲突一律返回 INDETERMINATE，
                // 保留恢复意图并退避，绝不写入零序号、绝不误判为 NOT_FOUND 重复发号、绝不误完成！
                log.warn("撤回通知身份校验未通过，保留恢复意图并返回 INDETERMINATE: origId={}, noticeId={}, reason={}",
                        originalMsgId, persisted.getId(), identityErr);
                return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
            }
            if (persisted.getId() == null || persisted.getId() <= 0
                    || persisted.getSeqNo() == null || persisted.getSeqNo() <= 0) {
                return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, null, false);
            }
            long sendTimeMs = persisted.getSendTime() != null
                    ? persisted.getSendTime().getTime() : System.currentTimeMillis();
            boolean hasDeliveryTask = batchStore.hasPendingOrDlqDelivery(persisted.getId());
            // P4-FIX3-04(P2-03)：缓存回填绝不把未发布（仍在暂存/DLQ或仍有待投递任务）的消息标为已发布，且绝不写入零序号
            boolean safePublished = !hasDeliveryTask && !lookup.fromUnpublishedStaging();
            PrivateMessageBatchStore.IdempotencyRecord backfill = new PrivateMessageBatchStore.IdempotencyRecord(
                    persisted.getId(), persisted.getSeqNo(),
                    sendTimeMs, computePayloadHash(persisted), safePublished);
            batchStore.saveIdempotencyRecordIfAbsent(recallIdempKey, backfill, privateIdempotencyTtlSeconds);
            if (!safePublished && hasDeliveryTask && compensationService != null) {
                compensationService.tryClaimAndDispatchExpired(persisted.getId(), System.currentTimeMillis());
            }
            boolean deliveryRecoverable = safePublished || hasDeliveryTask || compensationService == null;
            return new RecallNoticeLookup(
                    PrivateMessageBatchStore.LookupStatus.FOUND,
                    BeanUtils.copyProperties(persisted, PrivateMessageVO.class),
                    deliveryRecoverable);
        }
        return new RecallNoticeLookup(PrivateMessageBatchStore.LookupStatus.NOT_FOUND, null, false);
    }

    /**
     * P4-FIX5-05(P2-03)：严格解析 JSON 原始值中的正 Long 整数：
     * 仅接受 JSON 正整数（Byte/Short/Integer/Long/范围内 BigInteger）及兼容的规范正十进制整数字符串（^[1-9][0-9]{0,18}$），
     * 严格拒绝小数（如 42.9 / 42.0）、科学计数法、布尔值、null、0/负数、溢出及含空格/前导零/正号的非规范字符串。
     */
    static Long parseStrictPositiveLongJsonValue(Object raw) {
        if (raw == null || raw instanceof Boolean) {
            return null;
        }
        if (raw instanceof Byte || raw instanceof Short || raw instanceof Integer || raw instanceof Long) {
            long v = ((Number) raw).longValue();
            return v > 0 ? v : null;
        }
        if (raw instanceof java.math.BigInteger bi) {
            if (bi.signum() <= 0 || bi.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                return null;
            }
            return bi.longValueExact();
        }
        if (raw instanceof String s) {
            if (s.isEmpty() || s.length() > 19 || s.charAt(0) < '1' || s.charAt(0) > '9') {
                return null;
            }
            for (int i = 1; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') {
                    return null;
                }
            }
            try {
                long v = Long.parseLong(s);
                return v > 0 ? v : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /**
     * P4-FIX4-05 & P4-FIX5-05(P2-03)：统一严格核对撤回通知的会话双方、类型、localId、通知 ID、正序号与 JSON 原消息 ID；
     * 缺字段、空内容、JSON 损坏、非规范类型（小数/布尔/溢出）或值冲突均返回非空错误原因。
     */
    static String verifyRecallNoticeIdentity(PrivateMessage notice,
                                             Long originalMsgId,
                                             String convKey,
                                             Long sendId,
                                             String recallLocalId) {
        return verifyRecallNoticeIdentity(notice, originalMsgId, convKey, sendId, null, recallLocalId);
    }

    static String verifyRecallNoticeIdentity(PrivateMessage notice,
                                             Long originalMsgId,
                                             String convKey,
                                             Long sendId,
                                             Long expectedRecvId,
                                             String recallLocalId) {
        if (notice == null || originalMsgId == null || originalMsgId <= 0) {
            return "recall_notice_or_orig_id_null";
        }
        String baseErr = PrivateMessageBatchStore.validateIdentityStrict(
                notice, convKey, sendId, expectedRecvId, recallLocalId, MessageType.RECALL.code());
        if (baseErr != null) {
            return baseErr;
        }
        if (StrUtil.isBlank(notice.getContent())) {
            return "recall_content_blank";
        }
        try {
            Object parsed = JSON.parse(notice.getContent());
            if (!(parsed instanceof com.alibaba.fastjson.JSONObject obj) || !obj.containsKey("id")) {
                return "recall_content_missing_original_id";
            }
            Object rawId = obj.get("id");
            Long parsedOrigId = parseStrictPositiveLongJsonValue(rawId);
            if (parsedOrigId == null) {
                return "recall_content_invalid_original_id_type";
            }
            if (!originalMsgId.equals(parsedOrigId)) {
                return "recall_original_id_conflict";
            }
            return null;
        } catch (Exception e) {
            return "recall_content_invalid_json";
        }
    }

    /**
     * 跨主表与归档表回查已存在的 (convKey, sendId, localId) 消息（兼容旧调用）。
     */
    PrivateMessage findExistingMessageByLocalId(String convKey, Long sendId, String localId) {
        PrivateMessageBatchStore.ExistingMessageLookupResult r =
                lookupPersistedAndArchivedByLocalId(convKey, sendId, null, localId, null);
        return r.status() == PrivateMessageBatchStore.LookupStatus.FOUND ? r.message() : null;
    }

    private PrivateMessageBatchStore.ExistingMessageLookupResult lookupPersistedAndArchivedByLocalId(
            String convKey, Long sendId, Long expectedRecvId, String localId, Integer expectedType) {
        if (StrUtil.isBlank(convKey) || sendId == null || StrUtil.isBlank(localId)) {
            return PrivateMessageBatchStore.ExistingMessageLookupResult.notFound();
        }
        if (this.baseMapper != null) {
            try {
                LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
                wrapper.eq(PrivateMessage::getConvKey, convKey)
                        .eq(PrivateMessage::getSendId, sendId)
                        .eq(PrivateMessage::getLocalId, localId)
                        .orderByDesc(PrivateMessage::getId)
                        .last("limit 1");
                PrivateMessage persisted = this.getOne(wrapper);
                if (persisted != null) {
                    String err = PrivateMessageBatchStore.validateIdentityStrict(
                            persisted, convKey, sendId, expectedRecvId, localId, expectedType);
                    if (err != null) {
                        return PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate("main_db_" + err);
                    }
                    return PrivateMessageBatchStore.ExistingMessageLookupResult.found(persisted, false);
                }
            } catch (Exception e) {
                log.warn("回查主表 localId 异常（保持不确定状态，禁止当作未命中）: convKey={}, localId={}, err={}",
                        convKey, localId, e.getMessage());
                return PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate(
                        "main_db_query_error: " + e.getMessage());
            }
        }
        PrivateMessageBatchStore.ExistingMessageLookupResult archived =
                batchStore.findArchivedByLocalIdStrict(convKey, sendId, localId, expectedType);
        if (archived == null) {
            return PrivateMessageBatchStore.ExistingMessageLookupResult.notFound();
        }
        if (archived.status() == PrivateMessageBatchStore.LookupStatus.FOUND && archived.message() != null) {
            String err = PrivateMessageBatchStore.validateIdentityStrict(
                    archived.message(), convKey, sendId, expectedRecvId, localId, expectedType);
            if (err != null) {
                return PrivateMessageBatchStore.ExistingMessageLookupResult.indeterminate("archive_" + err);
            }
        }
        return archived;
    }

    /**
     * P1-R03：后台定时扫描未完成的撤回恢复意图。
     * 先核实原消息在 Redis Pending 或 MySQL 中确已处于 RECALL 状态，再推进取消与撤回通知补建；
     * 若原消息未撤回（上次在状态更新前已失败），超保护期后直接清理放弃的意图，绝不误发撤回通知。
     */
    @Scheduled(fixedDelay = 3000)
    public void scheduledRecoverPendingRecalls() {
        recoverPendingRecalls(System.currentTimeMillis());
    }

    int recoverPendingRecalls(long nowMs) {
        Map<Long, String> due = batchStore.claimDueRecallRecoveries(nowMs, 20, nowMs + 10_000L);
        if (due == null || due.isEmpty()) {
            return 0;
        }
        int recovered = 0;
        for (Map.Entry<Long, String> entry : due.entrySet()) {
            Long origId = entry.getKey();
            try {
                RecallRecoveryTask task = JSON.parseObject(entry.getValue(), RecallRecoveryTask.class);
                if (task == null || task.getOriginalMsgId() == null) {
                    batchStore.completeRecallRecovery(origId);
                    continue;
                }
                PrivateMessage staged = batchStore.findPending(origId);
                PrivateMessage persisted = this.baseMapper != null ? this.getById(origId) : null;
                boolean stagedRecalled = staged != null && MessageStatus.RECALL.code().equals(staged.getStatus());
                boolean dbRecalled = persisted != null && MessageStatus.RECALL.code().equals(persisted.getStatus());
                if (!stagedRecalled && !dbRecalled) {
                    if (nowMs - task.getCreatedAtMs() >= RECALL_RECOVERY_ABANDON_MS) {
                        batchStore.completeRecallRecovery(origId);
                    }
                    continue;
                }
                // 幂等收敛两端状态
                if (staged != null && !stagedRecalled) {
                    batchStore.updatePendingStatusIfNot(origId, MessageStatus.RECALL.code());
                }
                if (persisted != null && !dbRecalled && this.baseMapper != null) {
                    LambdaUpdateWrapper<PrivateMessage> uw = Wrappers.lambdaUpdate();
                    uw.eq(PrivateMessage::getId, origId)
                            .ne(PrivateMessage::getStatus, MessageStatus.RECALL.code())
                            .set(PrivateMessage::getStatus, MessageStatus.RECALL.code());
                    this.update(uw);
                }
                PrivateMessage original = persisted != null ? persisted : staged;
                if (original == null) {
                    original = new PrivateMessage();
                    original.setId(origId);
                    original.setConvKey(task.getConvKey());
                    original.setSendId(task.getSendId());
                    original.setRecvId(task.getRecvId());
                    original.setStatus(MessageStatus.RECALL.code());
                }
                UserSession recoverySession = new UserSession();
                recoverySession.setUserId(task.getSendId());
                recoverySession.setTerminal(task.getSenderTerminal() != null
                        ? task.getSenderTerminal() : IMTerminalType.WEB.code());
                ensureRecallNoticeAndCleanup(original, recoverySession, task.getRecallTip());
                recovered++;
            } catch (Exception e) {
                long backoffMs = 20_000L;
                batchStore.registerRecallRecoveryIntent(origId, entry.getValue(), nowMs + backoffMs);
                log.warn("后台恢复未完成私聊撤回通知失败，保留恢复意图并退避 {}ms 重试, origMsgId={}", backoffMs, origId, e);
            }
        }
        return recovered;
    }

    private PrivateMessageVO buildExistingRecallVo(PrivateMessage recalled, String recallTip) {
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setSendId(recalled.getSendId());
        vo.setRecvId(recalled.getRecvId());
        vo.setType(MessageType.RECALL.code());
        vo.setStatus(MessageStatus.RECALL.code());
        vo.setSendTime(recalled.getSendTime());
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.put("id", recalled.getId());
        contentMap.put("tip", recallTip);
        vo.setContent(JSON.toJSONString(contentMap));
        return vo;
    }


    @Override
    public List<PrivateMessageVO> loadOfflineMessage(Long minId) {
        long time = System.currentTimeMillis();
        UserSession session = SessionContext.getSession();
        // 只能拉取最近N天的消息，先把时间窗口映射为 id 下界，主查询走 (recv_id,id)/(send_id,id) 索引范围
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        Long finalMinId = Math.max(minId, findOfflineTimeWindowBoundId(minDate));
        long upper = batchStore.flushOffline(session.getUserId(), finalMinId);
        // send_id = ? OR recv_id = ? 无法用单个索引按 id 倒序扫描，拆成两次查询再合并取最新的 N 条
        List<PrivateMessage> messages = new ArrayList<>(
                listOfflineMessages(PrivateMessage::getRecvId, session.getUserId(), finalMinId, minDate, upper));
        messages.addAll(listOfflineMessages(PrivateMessage::getSendId, session.getUserId(), finalMinId, minDate, upper));
        messages = messages.stream()
                .collect(Collectors.toMap(PrivateMessage::getId, Function.identity(), (a, b) -> a))
                .values().stream()
                .sorted(Comparator.comparing(PrivateMessage::getId).reversed())
                .limit(Constant.MAX_OFFLINE_MESSAGE_SIZE)
                .collect(Collectors.toList());
        // 保证每个会话至少会拉到一条消息
        if (messages.size() >= Constant.MAX_OFFLINE_MESSAGE_SIZE) {
            messages = appendLastMessageInConversation(messages, minId, upper);
        }
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatType(session.getUserId(), ChatType.PRIVATE.getCode());
        // 整个会话删除的消息不在重复推送
        messages = messages.stream().filter(m -> !isDeleteChat(m, deletions)).collect(Collectors.toList());
        // 批量读取 Redis 最新私聊已读水位线，保证异步刷库窗口内离线拉取状态强一致
        List<String> pairs = messages.stream()
                .map(m -> m.getSendId() + ":" + m.getRecvId())
                .distinct()
                .collect(Collectors.toList());
        Map<String, Long> readPositions = readPositionStore.multiGetPrivatePositions(pairs);
        // 更新消息为送达状态（已在 Redis 标记为已读的不再降级为已送达）
        List<Long> messageIds = messages.stream().filter(m -> m.getRecvId().equals(session.getUserId()))
                .filter(m -> m.getStatus().equals(MessageStatus.PENDING.code()))
                .filter(m -> {
                    Long readPos = readPositions.get(m.getSendId() + ":" + m.getRecvId());
                    return readPos == null || m.getId() > readPos;
                })
                .map(PrivateMessage::getId)
                .collect(Collectors.toList());
        if (!messageIds.isEmpty()) {
            LambdaUpdateWrapper<PrivateMessage> updateWrapper = Wrappers.lambdaUpdate();
            updateWrapper.in(PrivateMessage::getId, messageIds)
                    .eq(PrivateMessage::getStatus, MessageStatus.PENDING.code())
                    .set(PrivateMessage::getStatus, MessageStatus.DELIVERED.code());
            update(updateWrapper);
            // P4-07 & P1-R06 离线拉取后按当前终端权威连接标识清理等待任务，禁止空代次无条件删除新连接任务
            if (deliveryAckTracker != null) {
                String activeConnGen = deliveryAckTracker.getActiveConnGen(session.getUserId(), session.getTerminal());
                deliveryAckTracker.acknowledgeTerminal(session.getUserId(), session.getTerminal(), messageIds, activeConnGen);
            }
        }
        // 转换vo
        List<PrivateMessageVO> vos = messages.stream().map(m -> {
            PrivateMessageVO vo = BeanUtils.copyProperties(m, PrivateMessageVO.class);
            vo.setDeleted(isDeleteMessage(m, deletions));
            if (!MessageStatus.RECALL.code().equals(vo.getStatus())) {
                Long readPos = readPositions.get(m.getSendId() + ":" + m.getRecvId());
                if (readPos != null && m.getId() <= readPos) {
                    vo.setStatus(MessageStatus.READED.code());
                }
            }
            return vo;
        }).toList();
        log.info("拉取离线私聊消息,用户id:{},数量:{},耗时:{},minId:{}", session.getUserId(), vos.size(),
                System.currentTimeMillis() - time, minId);
        return vos.stream().sorted(Comparator.comparing(PrivateMessageVO::getId)).collect(Collectors.toList());
    }

    @Override
    public void readedMessage(Long friendId, Long messageId) {
        UserSession session = SessionContext.getSession();
        // 如果前端没有传消息id,取出最后一条消息id
        String convKey = ConvUtil.buildConvKey(session.getUserId(), friendId);
        if (Objects.isNull(messageId)) {
            messageId = findMaxMessageId(convKey);
            if (messageId < 0) {
                return;
            }
        }
        // 缓存缺失时先回源获取历史最大已读位置作为下界，避免全历史范围扫描
        long fallbackOldId = 0L;
        if (Objects.isNull(readPositionStore.getCachedPrivatePosition(friendId, session.getUserId()))) {
            fallbackOldId = Math.max(0L, getMaxReadedId(friendId, session.getUserId()));
        }
        // Redis Lua 原子推进已读游标并登记异步刷库脏区间，无全局锁竞争、天然幂等防回退
        ReadPositionStore.AdvanceResult advance = readPositionStore.advancePrivatePosition(
                friendId, session.getUserId(), messageId, fallbackOldId);
        if (!advance.advanced()) {
            return;
        }
        // 仅在游标真正推进后，推送消息给自己的其他终端，清空会话列表上的未读数量
        PrivateMessageVO msgInfo = new PrivateMessageVO();
        msgInfo.setType(MessageType.READED.code());
        msgInfo.setSendId(session.getUserId());
        msgInfo.setRecvId(friendId);
        String convRouteKey = RouteKeyUtil.privateRouteKeyFromConvKey(convKey);
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setData(msgInfo);
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setSendToSelf(true);
        sendMessage.setSendResult(false);
        sendMessage.setRouteKey(convRouteKey);
        imClient.sendPrivateMessage(sendMessage);
        // 推送回执消息给对方，更新已读状态（P4-09 支持短窗口合并，高频连续已读仅推最大已读 ID）
        if (privateReceiptWindowEnabled) {
            readPositionStore.enqueuePrivateReceipt(session.getUserId(), friendId, advance.newId());
        } else {
            pushPrivateReceiptToPeer(session.getUserId(), session.getTerminal(), friendId, advance.newId(), convRouteKey);
        }
        log.info("消息已读，接收方id:{},发送方id:{},游标:{}->{}", session.getUserId(), friendId,
                advance.oldId(), advance.newId());
    }

    /**
     * P4-09 & P2-01/P2-02 定时合并推送私聊已读回执窗口（有界领取 + 逐条异常隔离 + 发送确认后清理，失败按最大水位重排）。
     */
    @Scheduled(fixedDelayString = "${im.message.private-receipt.window-ms:80}")
    public void flushPrivateReceiptPushes() {
        if (!privateReceiptWindowEnabled) {
            return;
        }
        List<ReadPositionStore.PrivateReceiptWindow> windows = readPositionStore.claimPendingPrivateReceipts();
        if (windows.isEmpty()) {
            return;
        }
        for (ReadPositionStore.PrivateReceiptWindow w : windows) {
            try {
                String routeKey = RouteKeyUtil.privateRouteKey(w.readerId(), w.friendId());
                pushPrivateReceiptToPeer(w.readerId(), IMTerminalType.UNKNOW.code(), w.friendId(), w.maxReadedId(), routeKey);
                readPositionStore.ackPrivateReceipt(w);
            } catch (Exception e) {
                log.warn("私聊已读回执推送失败，保留最大水位等待重排: readerId={}, friendId={}, maxReadedId={}",
                        w.readerId(), w.friendId(), w.maxReadedId(), e);
                readPositionStore.nackPrivateReceipt(w);
            }
        }
    }

    private void pushPrivateReceiptToPeer(Long readerId, Integer readerTerminal, Long friendId,
                                          Long maxReadedId, String convRouteKey) {
        PrivateMessageVO msgInfo = new PrivateMessageVO();
        msgInfo.setType(MessageType.RECEIPT.code());
        msgInfo.setSendId(readerId);
        msgInfo.setRecvId(friendId);
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.put("id", maxReadedId);
        msgInfo.setContent(JSON.toJSONString(contentMap));
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(readerId, readerTerminal));
        sendMessage.setRecvId(friendId);
        sendMessage.setSendToSelf(false);
        sendMessage.setSendResult(false);
        sendMessage.setRouteKey(convRouteKey);
        sendMessage.setData(msgInfo);
        imClient.sendPrivateMessage(sendMessage);
    }

    @Override
    public Long getMaxReadedId(Long sendId, Long recvId) {
        Long cached = readPositionStore.getCachedPrivatePosition(sendId, recvId);
        if (!Objects.isNull(cached)) {
            return cached;
        }
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(PrivateMessage::getSendId, sendId);
        wrapper.eq(PrivateMessage::getRecvId, recvId);
        wrapper.eq(PrivateMessage::getStatus, MessageStatus.READED.code());
        wrapper.orderByDesc(PrivateMessage::getId);
        wrapper.select(PrivateMessage::getId).last("limit 1");
        PrivateMessage message = this.getOne(wrapper);
        if (!Objects.isNull(message)) {
            readPositionStore.cachePrivatePositionIfAbsent(sendId, recvId, message.getId());
            return message.getId();
        }
        return -1L;
    }

    /**
     * 消息 ID、会话序列号、会话最大 ID 在同一段 Lua 中分配，同一会话内两者顺序天然一致，无需会话级分布式锁。
     */
    @Override
    public void saveMessage(PrivateMessage message) {
        if (StrUtil.isEmpty(message.getLocalId())) {
            message.setLocalId(IdWorker.getIdStr());
        }
        String convKey = message.getConvKey();
        String seqKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, convKey);
        String maxIdKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, convKey);
        batchStore.enqueueNew(message, seqKey, maxIdKey, TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                () -> initSeqNo(convKey, seqKey));
    }

    @Override
    public PrivateMessage findExistingByLocalId(String convKey, Long sendId, Long recvId, String localId) {
        PrivateMessageBatchStore.ExistingMessageLookupResult r =
                lookupExistingByLocalId(convKey, sendId, recvId, localId, null);
        return r.status() == PrivateMessageBatchStore.LookupStatus.FOUND ? r.message() : null;
    }

    @Override
    public PrivateMessageBatchStore.ExistingMessageLookupResult lookupExistingByLocalId(
            String convKey, Long sendId, Long recvId, String localId, Integer expectedType) {
        if (StrUtil.isBlank(convKey) || sendId == null || StrUtil.isBlank(localId)) {
            return PrivateMessageBatchStore.ExistingMessageLookupResult.notFound();
        }
        PrivateMessageBatchStore.ExistingMessageLookupResult pendingOrDlq =
                batchStore.findPendingOrDlqByLocalIdStrict(convKey, sendId, recvId, localId, expectedType);
        if (pendingOrDlq != null && pendingOrDlq.status() != PrivateMessageBatchStore.LookupStatus.NOT_FOUND) {
            return pendingOrDlq;
        }
        return lookupPersistedAndArchivedByLocalId(convKey, sendId, recvId, localId, expectedType);
    }

    @Override
    public boolean saveMessageIdempotent(PrivateMessage message, String idempKey, long ttlSeconds) {
        if (StrUtil.isEmpty(message.getLocalId())) {
            message.setLocalId(IdWorker.getIdStr());
        }
        String convKey = message.getConvKey();
        long effectiveTtl = Math.max(60L, ttlSeconds);
        // P2-R02 & P4-FIX3-04(P2-02)：先查 Redis 幂等键，未命中时必须获取回查锁；拿锁失败、查验不完整或失去锁所有权均拒绝发号并保留重试
        PrivateMessageBatchStore.IdempotencyRecord cached = batchStore.findIdempotencyRecord(idempKey);
        if (cached != null) {
            message.setId(cached.id());
            message.setSeqNo(cached.seqNo());
            message.setSendTime(new Date(cached.sendTimeMs()));
            return false;
        }
        String lockToken = java.util.UUID.randomUUID().toString();
        boolean locked = batchStore.tryAcquireIdempFallbackLock(idempKey, lockToken, 10_000L);
        if (!locked) {
            throw new IllegalStateException("幂等回查锁获取失败，保留任务等待重试: idempKey=" + idempKey);
        }
        try {
            PrivateMessageBatchStore.IdempotencyRecord recheck = batchStore.findIdempotencyRecord(idempKey);
            if (recheck != null) {
                message.setId(recheck.id());
                message.setSeqNo(recheck.seqNo());
                message.setSendTime(new Date(recheck.sendTimeMs()));
                return false;
            }
            PrivateMessageBatchStore.ExistingMessageLookupResult lookup = lookupExistingByLocalId(
                    convKey, message.getSendId(), message.getRecvId(), message.getLocalId(), message.getType());
            if (lookup.status() == PrivateMessageBatchStore.LookupStatus.INDETERMINATE) {
                throw new IllegalStateException("幂等回查不完整，保留任务等待重试: " + lookup.errorReason());
            }
            if (lookup.status() == PrivateMessageBatchStore.LookupStatus.FOUND && lookup.message() != null) {
                PrivateMessage existed = lookup.message();
                long sendTimeMs = existed.getSendTime() != null
                        ? existed.getSendTime().getTime() : System.currentTimeMillis();
                long seqNo = existed.getSeqNo() != null ? existed.getSeqNo() : 0L;
                message.setId(existed.getId());
                message.setSeqNo(seqNo);
                message.setSendTime(new Date(sendTimeMs));
                boolean safePublished = !lookup.fromUnpublishedStaging()
                        && !batchStore.hasPendingOrDlqDelivery(existed.getId());
                PrivateMessageBatchStore.IdempotencyRecord backfill = new PrivateMessageBatchStore.IdempotencyRecord(
                        existed.getId(), seqNo, sendTimeMs, computePayloadHash(existed), safePublished);
                batchStore.saveIdempotencyRecordIfAbsent(idempKey, backfill, effectiveTtl);
                return false;
            }
            if (!batchStore.isIdempFallbackLockOwned(idempKey, lockToken)) {
                throw new IllegalStateException("幂等回查锁所有权已丢失，拒绝继续发号: idempKey=" + idempKey);
            }
            String seqKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, convKey);
            String maxIdKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, convKey);
            boolean created = batchStore.enqueueNewIdempotentWithDelivery(
                    message, seqKey, maxIdKey,
                    TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                    idempKey, computePayloadHash(message), effectiveTtl,
                    null, 0L, "",
                    PrivateMessageBatchStore.idempFallbackLockKey(idempKey), lockToken,
                    () -> initSeqNo(convKey, seqKey));
            if (!created) {
                PrivateMessageBatchStore.IdempotencyRecord race = batchStore.findIdempotencyRecord(idempKey);
                if (race != null) {
                    message.setId(race.id());
                    message.setSeqNo(race.seqNo());
                    message.setSendTime(new Date(race.sendTimeMs()));
                    return false;
                }
                PrivateMessageBatchStore.ExistingMessageLookupResult afterRace = lookupExistingByLocalId(
                        convKey, message.getSendId(), message.getRecvId(), message.getLocalId(), message.getType());
                if (afterRace.status() == PrivateMessageBatchStore.LookupStatus.FOUND && afterRace.message() != null) {
                    PrivateMessage existed = afterRace.message();
                    message.setId(existed.getId());
                    message.setSeqNo(existed.getSeqNo() != null ? existed.getSeqNo() : 0L);
                    message.setSendTime(existed.getSendTime() != null ? existed.getSendTime() : new Date());
                    return false;
                }
                throw new IllegalStateException("并发幂等冲突且未能确认既有消息身份，保留任务等待重试");
            }
            return true;
        } finally {
            batchStore.releaseIdempFallbackLock(idempKey, lockToken);
        }
    }

    @Override
    public List<PrivateMessageVO> loadHistoryMessage(PrivateMessageHistoryDTO dto) {
        batchStore.flushConversation(SessionContext.getSession().getUserId(), dto.getFriendId());
        UserSession session = SessionContext.getSession();
        String convKey = ConvUtil.buildConvKey(session.getUserId(), dto.getFriendId());
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(PrivateMessage::getConvKey, convKey);
        if (CollectionUtil.isNotEmpty(dto.getLocalIds())) {
            wrapper.in(PrivateMessage::getLocalId, dto.getLocalIds());
        } else if (CollectionUtil.isNotEmpty(dto.getSeqNos())) {
            wrapper.in(PrivateMessage::getSeqNo, dto.getSeqNos());
        } else if (!Objects.isNull(dto.getMaxSeqNo()) && !Objects.isNull(dto.getMinSeqNo())) {
            wrapper.between(PrivateMessage::getSeqNo, dto.getMinSeqNo(), dto.getMaxSeqNo());
        }
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        wrapper.ge(PrivateMessage::getSendTime, minDate);
        wrapper.orderByAsc(PrivateMessage::getSeqNo);
        wrapper.last("limit 100");
        List<PrivateMessage> messages = this.list(wrapper);
        if (CollectionUtil.isEmpty(messages)) {
            return new ArrayList<>();
        }
        // 已经删除的消息
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatIdAndType(session.getUserId(), ChatType.PRIVATE.getCode(),
                        dto.getFriendId());
        // 整个会话删掉的消息就不再推送了
        messages = messages.stream().filter(m -> !isDeleteChat(m, deletions)).collect(Collectors.toList());
        return toMessageVOs(messages, session.getUserId(), dto.getFriendId(), deletions);
    }

    @Override
    public MessageSyncVO<PrivateMessageVO> syncMessages(PrivateMessageSyncDTO dto) {
        long syncStartNanos = System.nanoTime();
        UserSession session = SessionContext.getSession();
        BenchRuntimeConfig.recordSyncArrival();
        try {
            rateLimiter.checkMessageSync(session.getUserId());
        } catch (GlobalException e) {
            BenchRuntimeConfig.recordSyncRateLimited();
            if (observabilityMetrics != null) {
                observabilityMetrics.recordSyncRequest("private", "rate_limited", System.nanoTime() - syncStartNanos);
            }
            throw e;
        }
        if (BenchRuntimeConfig.FAULT_ENABLED) {
            maybeInjectSyncFault();
        }
        BenchRuntimeConfig.recordSyncAccepted();
        String convKey = ConvUtil.buildConvKey(session.getUserId(), dto.getFriendId());
        long serverMaxSeqNo = findMaxSeqNo(convKey);
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatIdAndType(session.getUserId(), ChatType.PRIVATE.getCode(),
                        dto.getFriendId());
        Long maxDeleteChatMsgId = findMaxDeleteChatMessageId(deletions, dto.getFriendId());
        boolean needBaseline = Boolean.TRUE.equals(dto.getIncludeBaseline()) || dto.getFromSeqNo() == null;
        boolean confirmed = true;
        boolean flushedOnce = false;
        Long syncStartSeqNo = null;
        long originalFromSeqNo = dto.getFromSeqNo() != null ? dto.getFromSeqNo() : 1L;
        Long minDlqSeqNo = null;
        if (needBaseline) {
            if (serverMaxSeqNo <= 0) {
                syncStartSeqNo = 1L;
            } else {
                boolean hadPending = batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId());
                Long dlqBeforeBaseline = findPrefixDlqSeqNo(convKey, originalFromSeqNo, serverMaxSeqNo);
                PrivateMessage firstVisible = findFirstVisibleMessage(convKey, minDate, maxDeleteChatMsgId);
                boolean mayHaveEarlierPending = firstVisible == null
                        || (firstVisible.getSeqNo() != null && firstVisible.getSeqNo() > originalFromSeqNo);
                if (mayHaveEarlierPending && (hadPending || batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId()))) {
                    try {
                        BenchRuntimeConfig.recordSyncFlushPending();
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordSyncFlushPending("private");
                        }
                        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.failSyncFlush) {
                            throw new IllegalStateException("bench injected flushPending failure");
                        }
                        batchStore.flushConversation(session.getUserId(), dto.getFriendId());
                        flushedOnce = true;
                        firstVisible = findFirstVisibleMessage(convKey, minDate, maxDeleteChatMsgId);
                    } catch (Exception e) {
                        log.warn("私聊基线同步刷盘失败，暂不确认跳过区间,convKey:{}", convKey, e);
                        confirmed = false;
                    }
                }
                // P1-R01：每次 flushPending() 之后刷新未解决 DLQ 缺口；覆盖并发重放（查库前有缺口、查库后缺口已解除但首条可见消息仍滞后）
                minDlqSeqNo = findPrefixDlqSeqNo(convKey, originalFromSeqNo, serverMaxSeqNo);
                if (dlqBeforeBaseline != null
                        && (minDlqSeqNo == null || minDlqSeqNo > dlqBeforeBaseline)
                        && (firstVisible == null || firstVisible.getSeqNo() == null || firstVisible.getSeqNo() > dlqBeforeBaseline)) {
                    firstVisible = findFirstVisibleMessage(convKey, minDate, maxDeleteChatMsgId);
                    minDlqSeqNo = findPrefixDlqSeqNo(convKey, originalFromSeqNo, serverMaxSeqNo);
                    if (firstVisible == null || firstVisible.getSeqNo() == null || firstVisible.getSeqNo() > dlqBeforeBaseline) {
                        confirmed = false;
                        if (minDlqSeqNo == null || minDlqSeqNo > dlqBeforeBaseline) {
                            minDlqSeqNo = dlqBeforeBaseline;
                        }
                    }
                }
                boolean convPendingRemaining = batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId())
                        || batchStore.hasUnindexedLegacyPendingForConv(session.getUserId(), dto.getFriendId());
                if (firstVisible != null && firstVisible.getSeqNo() != null) {
                    syncStartSeqNo = firstVisible.getSeqNo();
                } else if (minDlqSeqNo != null) {
                    syncStartSeqNo = minDlqSeqNo;
                    confirmed = false;
                } else if (confirmed && !convPendingRemaining) {
                    syncStartSeqNo = serverMaxSeqNo + 1;
                } else {
                    confirmed = false;
                }
                if (minDlqSeqNo != null && (syncStartSeqNo == null || syncStartSeqNo > minDlqSeqNo)) {
                    syncStartSeqNo = minDlqSeqNo;
                    confirmed = false;
                }
                if (convPendingRemaining && (syncStartSeqNo == null || syncStartSeqNo > originalFromSeqNo)) {
                    confirmed = false;
                }
            }
        }
        int limit = dto.getLimit() == null ? 100 : Math.min(100, Math.max(1, dto.getLimit()));
        long requestedStart = dto.getFromSeqNo() != null
                ? dto.getFromSeqNo()
                : (syncStartSeqNo != null ? syncStartSeqNo : 1L);
        long requestedEnd = (dto.getToSeqNo() != null && dto.getToSeqNo() > 0)
                ? Math.min(dto.getToSeqNo(), serverMaxSeqNo)
                : serverMaxSeqNo;
        List<SeqRangeVO> prefixSkips = new ArrayList<>();
        long queryStart = requestedStart;
        if (syncStartSeqNo != null && queryStart < syncStartSeqNo) {
            long skipUpper = Math.min(syncStartSeqNo - 1, Math.max(requestedEnd, 0L));
            Long prefixGap = findPrefixDlqSeqNo(convKey, queryStart, skipUpper);
            if (prefixGap != null) {
                minDlqSeqNo = minDlqSeqNo == null ? prefixGap : Math.min(minDlqSeqNo, prefixGap);
                syncStartSeqNo = Math.min(syncStartSeqNo, prefixGap);
                skipUpper = Math.min(skipUpper, prefixGap - 1);
                confirmed = false;
            }
            if (confirmed && skipUpper >= queryStart) {
                prefixSkips.add(new SeqRangeVO(queryStart, skipUpper));
            }
            queryStart = minDlqSeqNo != null ? Math.min(syncStartSeqNo, minDlqSeqNo) : syncStartSeqNo;
        }
        if (serverMaxSeqNo <= 0 || queryStart > requestedEnd) {
            if (serverMaxSeqNo > 0) {
                // 空页提前返回前统一核查隐含或显式跳过的前缀区间与未确认 Pending
                long checkUpper = Math.max(requestedEnd, syncStartSeqNo != null ? syncStartSeqNo - 1 : 0L);
                Long emptyPageGap = checkUpper >= originalFromSeqNo
                        ? findPrefixDlqSeqNo(convKey, originalFromSeqNo, checkUpper) : null;
                if (emptyPageGap != null) {
                    confirmed = false;
                    if (syncStartSeqNo == null || syncStartSeqNo > emptyPageGap) {
                        syncStartSeqNo = emptyPageGap;
                    }
                    prefixSkips.clear();
                    if (originalFromSeqNo < emptyPageGap) {
                        long safeUpper = Math.min(emptyPageGap - 1, Math.max(requestedEnd, 0L));
                        if (safeUpper >= originalFromSeqNo && dto.getFromSeqNo() != null) {
                            prefixSkips.add(new SeqRangeVO(originalFromSeqNo, safeUpper));
                        }
                    }
                } else if (batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId())
                        || batchStore.hasUnindexedLegacyPendingForConv(session.getUserId(), dto.getFriendId())) {
                    confirmed = false;
                    prefixSkips.clear();
                }
            }
            MessageSyncVO<PrivateMessageVO> empty = new MessageSyncVO<>();
            empty.setMessages(new ArrayList<>());
            empty.setSkipRanges(confirmed ? SeqRangeUtil.merge(prefixSkips, null) : new ArrayList<>());
            empty.setSyncStartSeqNo(syncStartSeqNo);
            empty.setServerMaxSeqNo(serverMaxSeqNo);
            empty.setHasMore(false);
            empty.setNextSeqNo(Math.max(queryStart, requestedEnd));
            empty.setConfirmed(confirmed);
            return empty;
        }
        long queryEnd = Math.min(requestedEnd, queryStart + limit - 1);
        boolean hasMore = queryEnd < requestedEnd;
        boolean hadPendingBeforeQuery = !flushedOnce && batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId());
        Set<Long> dlqBeforeQuery = batchStore.findDlqSeqNosInRange(convKey, queryStart, queryEnd);
        List<PrivateMessage> rawMessages = listBySeqRange(convKey, queryStart, queryEnd);
        Map<Long, PrivateMessage> bySeq = indexBySeqNo(rawMessages);
        long expectedCount = queryEnd - queryStart + 1;
        if (bySeq.size() < expectedCount && (hadPendingBeforeQuery || batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId()))) {
            try {
                BenchRuntimeConfig.recordSyncFlushPending();
                if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.failSyncFlush) {
                    throw new IllegalStateException("bench injected flushPending failure");
                }
                batchStore.flushConversation(session.getUserId(), dto.getFriendId());
                flushedOnce = true;
                rawMessages = listBySeqRange(convKey, queryStart, queryEnd);
                bySeq = indexBySeqNo(rawMessages);
            } catch (Exception e) {
                log.warn("私聊缺口补拉刷盘失败，暂不确认缺失序号可跳过,convKey:{},range:[{},{}]",
                        convKey, queryStart, queryEnd, e);
                confirmed = false;
            }
        }
        // P1-05 & P1-R01：核对本页与前缀的未解决 DLQ 缺口；若查库前有缺口、查库后已重放解除但本页仍缺行，重新查库一次或暂缓确认
        Set<Long> unresolvedDlqSeqs = batchStore.findDlqSeqNosInRange(convKey, queryStart, queryEnd);
        if (bySeq.size() < expectedCount && !dlqBeforeQuery.isEmpty()) {
            boolean replayedWhileQuerying = false;
            for (Long prevGap : dlqBeforeQuery) {
                if (!bySeq.containsKey(prevGap) && !unresolvedDlqSeqs.contains(prevGap)) {
                    replayedWhileQuerying = true;
                    break;
                }
            }
            if (replayedWhileQuerying) {
                rawMessages = listBySeqRange(convKey, queryStart, queryEnd);
                bySeq = indexBySeqNo(rawMessages);
                unresolvedDlqSeqs = batchStore.findDlqSeqNosInRange(convKey, queryStart, queryEnd);
                for (Long prevGap : dlqBeforeQuery) {
                    if (!bySeq.containsKey(prevGap)) {
                        confirmed = false;
                        break;
                    }
                }
            }
        }
        if (bySeq.size() < expectedCount
                && (batchStore.hasPendingForConv(session.getUserId(), dto.getFriendId())
                || batchStore.hasUnindexedLegacyPendingForConv(session.getUserId(), dto.getFriendId()))) {
            confirmed = false;
        }
        if (!unresolvedDlqSeqs.isEmpty()) {
            for (Long dlqSeq : unresolvedDlqSeqs) {
                if (!bySeq.containsKey(dlqSeq)) {
                    confirmed = false;
                    if (needBaseline && (syncStartSeqNo == null || syncStartSeqNo > dlqSeq)) {
                        syncStartSeqNo = dlqSeq;
                    }
                    break;
                }
            }
        }
        // 基线或前缀最终复核：确保刷盘过程中新隔离到 DLQ 的前缀序号不会被跳过
        if (needBaseline && serverMaxSeqNo > 0) {
            long finalPrefixUpper = syncStartSeqNo != null ? Math.min(syncStartSeqNo - 1, serverMaxSeqNo) : queryStart - 1;
            if (finalPrefixUpper >= originalFromSeqNo) {
                Long finalPrefixGap = findPrefixDlqSeqNo(convKey, originalFromSeqNo, finalPrefixUpper);
                if (finalPrefixGap != null) {
                    confirmed = false;
                    if (syncStartSeqNo == null || syncStartSeqNo > finalPrefixGap) {
                        syncStartSeqNo = finalPrefixGap;
                    }
                    prefixSkips.clear();
                }
            }
        }
        List<PrivateMessage> visibleMessages = new ArrayList<>();
        List<Long> skippableSeqNos = new ArrayList<>();
        for (long seq = queryStart; seq <= queryEnd; seq++) {
            PrivateMessage m = bySeq.get(seq);
            if (m == null) {
                if (confirmed && !unresolvedDlqSeqs.contains(seq)) {
                    skippableSeqNos.add(seq);
                }
                continue;
            }
            boolean expired = m.getSendTime() != null && m.getSendTime().before(minDate);
            if (expired || isDeleteChat(m, deletions)) {
                skippableSeqNos.add(seq);
            } else {
                visibleMessages.add(m);
            }
        }
        MessageSyncVO<PrivateMessageVO> result = new MessageSyncVO<>();
        result.setMessages(toMessageVOs(visibleMessages, session.getUserId(), dto.getFriendId(), deletions));
        List<SeqRangeVO> mergedSkips = SeqRangeUtil.merge(confirmed ? prefixSkips : null, skippableSeqNos);
        result.setSkipRanges(mergedSkips);
        result.setSyncStartSeqNo(syncStartSeqNo);
        result.setServerMaxSeqNo(serverMaxSeqNo);
        result.setHasMore(hasMore);
        result.setNextSeqNo(hasMore ? queryEnd + 1 : queryEnd);
        result.setConfirmed(confirmed);
        if (observabilityMetrics != null) {
            observabilityMetrics.recordSyncSkipRanges("private", mergedSkips.size());
            observabilityMetrics.recordSyncRequest("private", confirmed ? "accepted" : "unconfirmed",
                    System.nanoTime() - syncStartNanos);
        }
        return result;
    }

    /**
     * P1-R01：有界查询 [rangeStart, rangeEnd] 内首个未解决 DLQ 缺口序号，兼容按会话最小 DLQ 查询。
     */
    private Long findPrefixDlqSeqNo(String convKey, long rangeStart, long rangeEnd) {
        if (rangeStart > rangeEnd) {
            return null;
        }
        Long bounded = batchStore.findFirstDlqSeqNoInRange(convKey, rangeStart, rangeEnd);
        if (bounded != null && bounded > 0) {
            return bounded;
        }
        Long convMin = batchStore.findMinDlqSeqNoForConv(convKey);
        if (convMin != null && convMin > 0 && convMin >= rangeStart && convMin <= rangeEnd) {
            return convMin;
        }
        return null;
    }

    @Override
    public Map<Long, Long> findMaxSeqNos(List<Long> friendIds) {
        if (CollectionUtil.isEmpty(friendIds)) {
            return Collections.emptyMap();
        }
        UserSession session = SessionContext.getSession();
        List<Long> uniqueIds = friendIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> convKeys = uniqueIds.stream()
                .map(fid -> ConvUtil.buildConvKey(session.getUserId(), fid))
                .collect(Collectors.toList());
        List<String> seqKeys = convKeys.stream()
                .map(ck -> StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, ck))
                .collect(Collectors.toList());
        List<Long> cached = batchStore.multiGetSeqValues(seqKeys);
        Map<Long, Long> result = new LinkedHashMap<>();
        for (int i = 0; i < uniqueIds.size(); i++) {
            Long cachedSeq = i < cached.size() ? cached.get(i) : null;
            long maxSeq = cachedSeq != null ? cachedSeq : findMaxSeqNoFromDb(convKeys.get(i));
            result.put(uniqueIds.get(i), Math.max(0L, maxSeq));
        }
        return result;
    }

    private List<PrivateMessageVO> toMessageVOs(List<PrivateMessage> messages, Long userId, Long friendId,
                                                List<MessageDeletion> deletions) {
        if (CollectionUtil.isEmpty(messages)) {
            return new ArrayList<>();
        }
        // 叠加 Redis 最新私聊已读水位线（双方两个方向），保证异步刷库窗口内历史消息状态一致
        List<String> pairs = List.of(
                userId + ":" + friendId,
                friendId + ":" + userId
        );
        Map<String, Long> readPositions = readPositionStore.multiGetPrivatePositions(pairs);
        return messages.stream().map(m -> {
            PrivateMessageVO vo = BeanUtils.copyProperties(m, PrivateMessageVO.class);
            vo.setDeleted(isDeleteMessage(m, deletions));
            if (!MessageStatus.RECALL.code().equals(vo.getStatus())) {
                Long readPos = readPositions.get(m.getSendId() + ":" + m.getRecvId());
                if (readPos != null && m.getId() <= readPos) {
                    vo.setStatus(MessageStatus.READED.code());
                }
            }
            return vo;
        }).collect(Collectors.toList());
    }

    private void maybeInjectSyncFault() {
        if (BenchRuntimeConfig.failSyncRedis) {
            throw new GlobalException("模拟Redis异常，请稍后重试");
        }
        int delayMs = BenchRuntimeConfig.syncInjectDelayMs;
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        int code = BenchRuntimeConfig.syncInjectErrorCode;
        if (code != 0 && BenchRuntimeConfig.syncInjectRemaining.get() > 0
                && BenchRuntimeConfig.syncInjectRemaining.decrementAndGet() >= 0) {
            throw new GlobalException(code, "模拟补拉故障 HTTP " + code);
        }
    }

    private List<PrivateMessage> listBySeqRange(String convKey, long startSeqNo, long endSeqNo) {
        BenchRuntimeConfig.recordSyncDbQuery();
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(PrivateMessage::getConvKey, convKey);
        wrapper.between(PrivateMessage::getSeqNo, startSeqNo, endSeqNo);
        wrapper.orderByAsc(PrivateMessage::getSeqNo);
        return this.list(wrapper);
    }

    private Map<Long, PrivateMessage> indexBySeqNo(List<PrivateMessage> messages) {
        Map<Long, PrivateMessage> bySeq = new HashMap<>();
        if (messages == null) {
            return bySeq;
        }
        for (PrivateMessage m : messages) {
            if (m.getSeqNo() != null) {
                bySeq.putIfAbsent(m.getSeqNo(), m);
            }
        }
        return bySeq;
    }

    private PrivateMessage findFirstVisibleMessage(String convKey, Date minDate, Long maxDeleteChatMsgId) {
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(PrivateMessage::getSeqNo);
        wrapper.eq(PrivateMessage::getConvKey, convKey);
        wrapper.ge(PrivateMessage::getSendTime, minDate);
        if (maxDeleteChatMsgId != null) {
            wrapper.gt(PrivateMessage::getId, maxDeleteChatMsgId);
        }
        wrapper.orderByAsc(PrivateMessage::getSeqNo);
        wrapper.last("limit 1");
        return this.getOne(wrapper);
    }

    long findMaxSeqNo(String convKey) {
        String seqKey = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ, convKey);
        Long cached = batchStore.getSeqValue(seqKey);
        if (cached != null) {
            return cached;
        }
        return findMaxSeqNoFromDb(convKey);
    }

    long findMaxSeqNoFromDb(String convKey) {
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(PrivateMessage::getSeqNo);
        wrapper.eq(PrivateMessage::getConvKey, convKey);
        wrapper.orderByDesc(PrivateMessage::getSeqNo);
        wrapper.last("limit 1");
        PrivateMessage lastMessage = this.getOne(wrapper);
        if (lastMessage != null && lastMessage.getSeqNo() != null) {
            return lastMessage.getSeqNo();
        }
        Long archivedSeqNo = selectArchivedMaxSeqNo(convKey);
        return archivedSeqNo != null ? archivedSeqNo : 0L;
    }

    Long selectArchivedMaxSeqNo(String convKey) {
        return baseMapper == null ? null : baseMapper.selectArchivedMaxSeqNo(convKey);
    }

    private Long findMaxDeleteChatMessageId(List<MessageDeletion> deletions, Long friendId) {
        if (CollectionUtil.isEmpty(deletions)) {
            return null;
        }
        Long maxId = null;
        for (MessageDeletion deletion : deletions) {
            if (friendId.equals(deletion.getChatId())
                    && DeleteType.BY_CHAT.getCode().equals(deletion.getDeleteType())
                    && deletion.getMessageId() != null) {
                if (maxId == null || deletion.getMessageId() > maxId) {
                    maxId = deletion.getMessageId();
                }
            }
        }
        return maxId;
    }

    @Override
    public void deleteMessage(MessageDeleteDTO dto) {
        UserSession session = SessionContext.getSession();
        messageDeletionService.deleteByMessage(session.getUserId(), ChatType.PRIVATE.getCode(), dto.getChatId(),
                dto.getMessageIds());
    }

    @Override
    public void deleteChat(ChatDeleteDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        // 查询会话最大消息id
        String convKey = ConvUtil.buildConvKey(userId, dto.getChatId());
        Long maxMessageId = this.findMaxMessageId(convKey);
        if (maxMessageId < 0) {
            return;
        }
        messageDeletionService.deleteByChat(userId, ChatType.PRIVATE.getCode(), dto.getChatId(), maxMessageId);
    }


    /**
     * 会话序列号缓存缺失时，从库里的最大序号恢复（只写入当前最大值，下一条由 Lua 自增得到）
     */
    private void initSeqNo(String convKey, String key) {
        // 按会话粒度加锁，避免冷启动或缓存重建时所有会话在单把全局锁上串行排队
        RLock lock = redissonClient.getLock(StrUtil.join(":", RedisKey.IM_LOCK_PRIVATE_MESSAGE_MAX_SEQ, convKey));
        lock.lock();
        try {
            if (Boolean.TRUE.equals(redisTemplate.hasKey(key))) {
                return;
            }
            LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
            wrapper.eq(PrivateMessage::getConvKey, convKey);
            wrapper.orderByDesc(PrivateMessage::getSeqNo);
            wrapper.last("limit 1");
            PrivateMessage lastMessage = this.getOne(wrapper);
            long seqNo = 0L;
            if (!Objects.isNull(lastMessage) && !Objects.isNull(lastMessage.getSeqNo())) {
                seqNo = lastMessage.getSeqNo();
            } else {
                // 会话消息可能已全部归档，序号必须接着归档表继续，否则会与历史消息重复
                Long archivedSeqNo = baseMapper.selectArchivedMaxSeqNo(convKey);
                if (!Objects.isNull(archivedSeqNo)) {
                    seqNo = archivedSeqNo;
                }
            }
            redisTemplate.opsForValue().setIfAbsent(key, seqNo);
        } finally {
            lock.unlock();
        }
    }

    Long findMaxMessageId(String convKey) {
        String key = StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, convKey);
        Object id = redisTemplate.opsForValue().get(key);
        if (!Objects.isNull(id)) {
            return Long.parseLong(id.toString());
        }
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(PrivateMessage::getConvKey, convKey);
        wrapper.orderByDesc(PrivateMessage::getId);
        wrapper.last("limit 1");
        PrivateMessage message = this.getOne(wrapper);
        if (!Objects.isNull(message)) {
            redisTemplate.opsForValue().set(key, message.getId());
            return message.getId();
        }
        return -1L;
    }

    private List<PrivateMessage> listOfflineMessages(SFunction<PrivateMessage, ?> userColumn, Long userId,
                                                     Long minId, Date minDate, long upper) {
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(userColumn, userId);
        wrapper.gt(PrivateMessage::getId, minId);
        wrapper.le(PrivateMessage::getId, upper);
        wrapper.ge(PrivateMessage::getSendTime, minDate);
        wrapper.orderByDesc(PrivateMessage::getId);
        wrapper.last("limit " + Constant.MAX_OFFLINE_MESSAGE_SIZE);
        return this.list(wrapper);
    }

    /**
     * 查询离线时间窗口外的最后一条消息 id，作为 id > bound 的下界。
     */
    private Long findOfflineTimeWindowBoundId(Date minDate) {
        String key = RedisKey.IM_PRIVATE_OFFLINE_TIME_MIN_ID;
        Object cached = redisTemplate.opsForValue().get(key);
        if (!Objects.isNull(cached)) {
            return Long.parseLong(cached.toString());
        }
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(PrivateMessage::getId);
        wrapper.le(PrivateMessage::getSendTime, minDate);
        wrapper.orderByDesc(PrivateMessage::getSendTime);
        wrapper.orderByDesc(PrivateMessage::getId);
        wrapper.last("limit 1");
        PrivateMessage message = this.getOne(wrapper);
        if (Objects.isNull(message)) {
            return 0L;
        }
        redisTemplate.opsForValue().set(key, message.getId(), 30, TimeUnit.MINUTES);
        return message.getId();
    }

    private void validMessage(PrivateMessageDTO dto) {
        // 业务卡片只能由服务端生成,防止伪造房源/预约卡片
        if (MessageType.HOUSE_CARD.code().equals(dto.getType()) || MessageType.APPOINTMENT_CARD.code().equals(dto.getType())
            || MessageType.CONTRACT_CARD.code().equals(dto.getType())) {
            throw new GlobalException("不支持发送该类型的消息");
        }
        // 文字消息-长度校验
        if (MessageType.TEXT.code().equals(dto.getType()) && dto.getContent().length() > Constant.MAX_MESSAGE_LENGTH) {
            throw new GlobalException(String.format("消息长度不能大于%s个字符", Constant.MAX_MESSAGE_LENGTH));
        }
        try {
            // 非文字消息-保证数据格式是json,防止前端报错
            if (!MessageType.TEXT.code().equals(dto.getType())) {
                JSON.parse(dto.getContent());
            }
        } catch (Exception e) {
            throw new GlobalException("消息格式异常");
        }
    }

    List<PrivateMessage> appendLastMessageInConversation(List<PrivateMessage> messages, Long minId, long upper) {
        UserSession session = SessionContext.getSession();
        List<Long> fIds = friendService.findFriendIds();
        Set<Long> existIds = messages.stream().map(m -> getFriendId(session, m)).collect(Collectors.toSet());
        // 移除已经拉到消息的会话
        fIds.removeAll(existIds);
        if (fIds.isEmpty()) {
            return messages;
        }
        List<String> keys =
                fIds.stream().map(id -> buildMaxMessageIdKey(session.getUserId(), id)).collect(Collectors.toList());
        List<Object> maxMessageIds = redisTemplate.opsForValue().multiGet(keys);
        maxMessageIds =
                maxMessageIds.stream().filter(id -> !Objects.isNull(id) && Long.parseLong(id.toString()) > minId)
                        .collect(Collectors.toList());
        if (maxMessageIds.isEmpty()) {
            return messages;
        }
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        wrapper.ge(PrivateMessage::getSendTime, minDate);
        wrapper.in(PrivateMessage::getId, maxMessageIds);
        wrapper.le(PrivateMessage::getId, upper);
        List<PrivateMessage> lastMessages = this.list(wrapper);
        messages.addAll(lastMessages);
        return messages;
    }

    private Boolean isDeleteMessage(PrivateMessage message, List<MessageDeletion> deletions) {
        return deletions.stream().anyMatch(deletion -> {
            if (!message.getSendId().equals(deletion.getChatId()) && !message.getRecvId()
                    .equals(deletion.getChatId())) {
                return false;
            }
            if (DeleteType.BY_MESSAGE.getCode().equals(deletion.getDeleteType())) {
                return deletion.getMessageId().equals(message.getId());
            }
            return false;
        });
    }

    private Boolean isDeleteChat(PrivateMessage message, List<MessageDeletion> deletions) {
        return deletions.stream().anyMatch(deletion -> {
            if (!message.getSendId().equals(deletion.getChatId()) && !message.getRecvId()
                    .equals(deletion.getChatId())) {
                return false;
            }
            if (DeleteType.BY_CHAT.getCode().equals(deletion.getDeleteType())) {
                return deletion.getMessageId() >= message.getId();
            }
            return false;
        });
    }

    private Long getFriendId(UserSession session, PrivateMessage message) {
        return session.getUserId().equals(message.getSendId()) ? message.getRecvId() : message.getSendId();
    }

    private String buildMaxMessageIdKey(Long userId1, Long userId2) {
        return StrUtil.join(":", RedisKey.IM_PRIVATE_MESSAGE_MAX_ID, ConvUtil.buildConvKey(userId1, userId2));
    }
}
