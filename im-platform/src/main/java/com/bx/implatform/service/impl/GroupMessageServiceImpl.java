package com.bx.implatform.service.impl;

import com.bx.implatform.bench.BenchRuntimeConfig;
import com.bx.implatform.util.RateLimiter;

import cn.hutool.core.collection.CollStreamUtil;
import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.GroupDispatchReport;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.CommaTextUtils;
import com.bx.imcommon.util.RouteKeyUtil;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.ChatDeleteDTO;
import com.bx.implatform.dto.GroupMessageDTO;
import com.bx.implatform.dto.GroupMessageHistoryDTO;
import com.bx.implatform.dto.GroupMessageSyncDTO;
import com.bx.implatform.dto.MessageDeleteDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMemberInterval;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.GroupMessageMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.GroupMemberIntervalService;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.FanoutRateLimiter;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.util.SeqRangeUtil;
import com.bx.implatform.util.TimeIntervalUtil;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.MessageSyncVO;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GroupMessageServiceImpl extends ServiceImpl<GroupMessageMapper, GroupMessage> implements GroupMessageService {
    private final GroupMemberService groupMemberService;
    private final MessageDeletionService messageDeletionService;
    private final RedisTemplate<String, Object> redisTemplate;
    private final IMClient imClient;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final RedissonClient redissonClient;
    private final RateLimiter rateLimiter;
    private final ReadPositionStore readPositionStore;
    private final GroupMessageBatchStore batchStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GroupMemberIntervalService groupMemberIntervalService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MessageObservabilityMetrics observabilityMetrics;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FanoutRateLimiter fanoutRateLimiter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GroupDeliveryCompensationService compensationService;

    @Value("${im.message.idempotency.enabled:true}")
    private boolean idempotencyEnabled = true;

    @Value("${im.message.idempotency.ttl-seconds:86400}")
    private long idempotencyTtlSeconds = 86400L;

    @Value("${im.message.idempotency.db-fallback:false}")
    private boolean idempotencyDbFallback = false;

    private static final long ONLINE_ESTIMATE_TTL_MS = 5_000L;
    private static final int MAX_CACHED_GROUP_ESTIMATES = 4096;
    private final ConcurrentHashMap<Long, GroupOnlineEstimate> onlineEstimateCache = new ConcurrentHashMap<>();

    private record GroupOnlineEstimate(int totalOnline, Map<Integer, Integer> perServer, long updatedAtMs) {
    }

    @jakarta.annotation.PostConstruct
    void registerStoreMetrics() {
        if (observabilityMetrics != null && batchStore != null) {
            observabilityMetrics.registerStoreGauge(
                    "im.group.store.pending.count",
                    "Pending group messages in Redis staging awaiting MySQL batch flush",
                    batchStore,
                    GroupMessageBatchStore::getPendingCount);
            observabilityMetrics.registerStoreGauge(
                    "im.group.store.oldest.age.ms",
                    "Age in milliseconds of the oldest staged group message",
                    batchStore,
                    GroupMessageBatchStore::getOldestPendingAgeMs);
            observabilityMetrics.registerStoreGauge(
                    "im.group.store.flush.consecutive.failures",
                    "Consecutive batch flush failures for group message staging store",
                    batchStore,
                    GroupMessageBatchStore::getConsecutiveFlushFailures);
        }
    }

    void setGroupMemberIntervalService(GroupMemberIntervalService groupMemberIntervalService) {
        this.groupMemberIntervalService = groupMemberIntervalService;
    }

    void setObservabilityMetrics(MessageObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    void setFanoutRateLimiter(FanoutRateLimiter fanoutRateLimiter) {
        this.fanoutRateLimiter = fanoutRateLimiter;
    }

    void setCompensationService(GroupDeliveryCompensationService compensationService) {
        this.compensationService = compensationService;
    }

    void setIdempotencyConfig(boolean enabled, long ttlSeconds, boolean dbFallback) {
        this.idempotencyEnabled = enabled;
        this.idempotencyTtlSeconds = Math.max(60L, ttlSeconds);
        this.idempotencyDbFallback = dbFallback;
    }
    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();

    @Override
    public GroupMessageVO sendMessage(GroupMessageDTO dto) {
        long tTotalStart = System.nanoTime();
        long tStage = tTotalStart;
        validMessage(dto);
        UserSession session = SessionContext.getSession();
        GroupMember member = groupMemberService.findByGroupAndUserId(dto.getGroupId(), session.getUserId());
        // 是否在群聊里面（先校验身份和权限，再查重与申请限流预算）
        if (Objects.isNull(member) || Boolean.TRUE.equals(member.getQuit())) {
            throw new GlobalException("您已不在群聊里面，无法发送消息");
        }
        // 构建标准化的消息内容，用于幂等正文指纹比对与持久化
        GroupMessage message = BeanUtils.copyProperties(dto, GroupMessage.class);
        if (StrUtil.isBlank(message.getLocalId())) {
            message.setLocalId(IdWorker.getIdStr());
        }
        if (Objects.isNull(message.getReceipt())) {
            message.setReceipt(false);
        }
        if (Objects.isNull(message.getReceiptOk())) {
            message.setReceiptOk(false);
        }
        message.setSendId(session.getUserId());
        message.setSendTime(new Date());
        message.setSendNickName(member.getShowNickName());
        message.setAtUserIds(CommaTextUtils.asText(dto.getAtUserIds()));
        message.setStatus(MessageStatus.PENDING.code());
        // 过滤内容中的敏感词
        if (MessageType.TEXT.code().equals(dto.getType())) {
            message.setContent(sensitiveFilterUtil.filter(dto.getContent()));
        }
        recordSendStage("validate_auth", System.nanoTime() - tStage);

        boolean useIdempotency = idempotencyEnabled && !BenchRuntimeConfig.GROUP_LEGACY_LOCK
                && StrUtil.isNotBlank(dto.getLocalId());
        String idempKey = useIdempotency
                ? GroupMessageBatchStore.buildIdempotencyKey(dto.getGroupId(), session.getUserId(), message.getLocalId())
                : null;
        String contentHash = useIdempotency ? computePayloadHash(message) : null;

        // 1. 先查幂等映射：重复请求不消耗新序号与限流额度；若首次 Kafka 发送未确认则沿用原身份补发
        tStage = System.nanoTime();
        if (useIdempotency) {
            GroupMessageBatchStore.IdempotencyRecord existing = lookupExistingIdempotent(
                    idempKey, dto.getGroupId(), session.getUserId(), message.getLocalId(), contentHash);
            if (existing != null) {
                recordSendStage("idempotency", System.nanoTime() - tStage);
                GroupMessageVO hitVo = handleIdempotentHit(existing, idempKey, contentHash, message, session);
                recordSendStage("total", System.nanoTime() - tTotalStart);
                return hitVo;
            }
        }
        recordSendStage("idempotency", System.nanoTime() - tStage);

        // 2. 确认为新消息后再申请限流预算（用户级 + P3-09 扇出成本/网关负载/存储压力多维限流），严格在分配 seqNo 前执行
        tStage = System.nanoTime();
        rateLimiter.checkGroupMessage(session.getUserId());
        List<Long> memberUserIds = null;
        if (fanoutRateLimiter != null) {
            memberUserIds = groupMemberService.findUserIdsByGroupId(dto.getGroupId());
            int fallbackFanout = Math.max(1, memberUserIds.size() - 1);
            GroupOnlineEstimate est = resolveOnlineEstimate(dto.getGroupId(), fallbackFanout);
            int contentBytes = message.getContent() == null ? 0 : message.getContent().getBytes(StandardCharsets.UTF_8).length;
            fanoutRateLimiter.checkGroupFanout(dto.getGroupId(), est.totalOnline(), contentBytes, est.perServer());
        }
        recordSendStage("rate_limit", System.nanoTime() - tStage);

        // 3. 原子分配消息 id、群内 seq_no、写入暂存区并写入幂等映射
        tStage = System.nanoTime();
        if (useIdempotency) {
            Long groupId = message.getGroupId();
            String seqKey = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_SEQ, groupId);
            String maxIdKey = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_ID, groupId);
            boolean created = batchStore.enqueueNewIdempotent(
                    message, seqKey, maxIdKey,
                    TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                    idempKey, contentHash, idempotencyTtlSeconds,
                    () -> initSeqNo(groupId, seqKey));
            if (!created) {
                // 并发重入命中 Lua 原子去重：读取已存在的权威身份，绝不分配第二个 seqNo
                GroupMessageBatchStore.IdempotencyRecord concurrent = batchStore.findIdempotencyRecord(idempKey);
                if (concurrent == null) {
                    throw new GlobalException("消息正在提交中，请稍后重试");
                }
                recordSendStage("redis_enqueue", System.nanoTime() - tStage);
                GroupMessageVO raceVo = handleIdempotentHit(concurrent, idempKey, contentHash, message, session);
                recordSendStage("total", System.nanoTime() - tTotalStart);
                return raceVo;
            }
        } else {
            saveMessage(message);
        }
        recordSendStage("redis_enqueue", System.nanoTime() - tStage);

        BenchRuntimeConfig.maybeDelayBeforeKafka();
        tStage = System.nanoTime();
        DispatchOutcome outcome = dispatchGroupMessage(message, session, memberUserIds, idempKey);
        recordSendStage("kafka_publish", System.nanoTime() - tStage);
        if (useIdempotency && !outcome.hasFailures()) {
            batchStore.markIdempotentPublished(idempKey);
        }
        recordSendStage("total", System.nanoTime() - tTotalStart);
        log.debug("发送群聊消息,发送id:{},群聊id:{}", session.getUserId(), dto.getGroupId());
        return outcome.vo();
    }

    private record DispatchOutcome(GroupMessageVO vo, boolean hasFailures) {
    }

    private GroupOnlineEstimate resolveOnlineEstimate(Long groupId, int fallbackFanout) {
        GroupOnlineEstimate cached = onlineEstimateCache.get(groupId);
        if (cached != null && System.currentTimeMillis() - cached.updatedAtMs() < ONLINE_ESTIMATE_TTL_MS) {
            return cached;
        }
        return new GroupOnlineEstimate(Math.max(1, fallbackFanout), Collections.emptyMap(), 0L);
    }

    private void updateOnlineEstimate(Long groupId, GroupDispatchReport report) {
        if (groupId == null || report == null) {
            return;
        }
        if (onlineEstimateCache.size() >= MAX_CACHED_GROUP_ESTIMATES && !onlineEstimateCache.containsKey(groupId)) {
            onlineEstimateCache.clear();
        }
        int totalOnline = Math.max(1, report.getTotalOnlineTargets());
        Map<Integer, Integer> copy = report.getOnlineCountByServer().isEmpty()
                ? Collections.emptyMap()
                : Map.copyOf(report.getOnlineCountByServer());
        onlineEstimateCache.put(groupId, new GroupOnlineEstimate(totalOnline, copy, System.currentTimeMillis()));
    }

    private void recordSendStage(String stage, long nanos) {
        if (observabilityMetrics != null) {
            observabilityMetrics.recordGroupSendStage(stage, nanos);
        }
    }

    private GroupMessageBatchStore.IdempotencyRecord lookupExistingIdempotent(
            String idempKey, Long groupId, Long sendId, String localId, String contentHash) {
        GroupMessageBatchStore.IdempotencyRecord cached = batchStore.findIdempotencyRecord(idempKey);
        if (cached != null) {
            return cached;
        }
        if (!idempotencyDbFallback) {
            return null;
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, groupId)
                .eq(GroupMessage::getSendId, sendId)
                .eq(GroupMessage::getLocalId, localId)
                .orderByDesc(GroupMessage::getId)
                .last("limit 1");
        GroupMessage persisted = this.getOne(wrapper);
        if (persisted == null) {
            return null;
        }
        String persistedHash = computePayloadHash(persisted);
        long sendTimeMs = persisted.getSendTime() != null ? persisted.getSendTime().getTime() : System.currentTimeMillis();
        GroupMessageBatchStore.IdempotencyRecord record = new GroupMessageBatchStore.IdempotencyRecord(
                persisted.getId(), persisted.getSeqNo(), sendTimeMs, persistedHash, true);
        batchStore.saveIdempotencyRecordIfAbsent(idempKey, record, idempotencyTtlSeconds);
        return record;
    }

    private GroupMessageVO handleIdempotentHit(GroupMessageBatchStore.IdempotencyRecord existing,
                                               String idempKey,
                                               String requestHash,
                                               GroupMessage candidate,
                                               UserSession session) {
        if (StrUtil.isNotBlank(existing.contentHash()) && !existing.contentHash().equals(requestHash)) {
            throw new GlobalException("重复的localId且消息内容不一致");
        }
        candidate.setId(existing.id());
        candidate.setSeqNo(existing.seqNo());
        candidate.setSendTime(new Date(existing.sendTimeMs()));
        if (existing.published()) {
            log.debug("命中群聊消息幂等缓存(已发布), sendId:{}, groupId:{}, localId:{}, id:{}, seqNo:{}",
                    session.getUserId(), candidate.getGroupId(), candidate.getLocalId(), existing.id(), existing.seqNo());
            return convert(candidate);
        }
        // 首次分配成功但 Kafka 发送未确认：沿用原 id/seqNo 补发，不新分配序号
        log.info("命中群聊消息幂等缓存(补发投递), sendId:{}, groupId:{}, localId:{}, id:{}, seqNo:{}",
                session.getUserId(), candidate.getGroupId(), candidate.getLocalId(), existing.id(), existing.seqNo());
        DispatchOutcome outcome = dispatchGroupMessage(candidate, session, null, idempKey);
        if (!outcome.hasFailures()) {
            batchStore.markIdempotentPublished(idempKey);
        }
        return outcome.vo();
    }

    private DispatchOutcome dispatchGroupMessage(GroupMessage message, UserSession session,
                                                 List<Long> prefetchedMembers, String idempKey) {
        List<Long> userIds = prefetchedMembers != null
                ? prefetchedMembers
                : groupMemberService.findUserIdsByGroupId(message.getGroupId());
        userIds = userIds.stream().filter(id -> !session.getUserId().equals(id)).collect(Collectors.toList());
        GroupMessageVO vo = convert(message);
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        IMUserInfo senderInfo = new IMUserInfo(session.getUserId(), session.getTerminal());
        sendMessage.setSender(senderInfo);
        sendMessage.setRecvIds(userIds);
        sendMessage.setData(vo);
        String routeKey = "g:" + message.getGroupId();
        sendMessage.setRouteKey(routeKey);

        if (compensationService != null) {
            GroupDispatchReport report = imClient.sendGroupMessageWithReport(sendMessage);
            if (report != null) {
                updateOnlineEstimate(message.getGroupId(), report);
                if (report.hasFailures()) {
                    compensationService.enqueueFailedServers(
                            vo, senderInfo, routeKey, sendMessage.getSendResult(), idempKey, report);
                    return new DispatchOutcome(vo, true);
                }
                return new DispatchOutcome(vo, false);
            }
        }
        imClient.sendGroupMessage(sendMessage);
        return new DispatchOutcome(vo, false);
    }

    static String computePayloadHash(GroupMessage message) {
        String raw = Objects.toString(message.getType(), "")
                + "\0" + Objects.toString(message.getContent(), "")
                + "\0" + Objects.toString(message.getAtUserIds(), "")
                + "\0" + Boolean.TRUE.equals(message.getReceipt());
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

    @Override
    public GroupMessageVO recallMessage(Long id) {
        UserSession session = SessionContext.getSession();
        GroupMessage recallMessage = this.getById(id);
        if (Objects.isNull(recallMessage)) {
            recallMessage = batchStore.findPending(id);
        }
        if (Objects.isNull(recallMessage)) {
            throw new GlobalException("消息不存在");
        }
        if (!recallMessage.getSendId().equals(session.getUserId())) {
            throw new GlobalException("这条消息不是由您发送,无法撤回");
        }
        if (System.currentTimeMillis() - recallMessage.getSendTime()
                .getTime() > IMConstant.ALLOW_RECALL_SECOND * 1000) {
            throw new GlobalException("消息已发送超过5分钟，无法撤回");
        }
        // 判断是否在群里
        GroupMember member = groupMemberService.findByGroupAndUserId(recallMessage.getGroupId(), session.getUserId());
        if (Objects.isNull(member) || Boolean.TRUE.equals(member.getQuit())) {
            throw new GlobalException("您已不在群聊里面，无法撤回消息");
        }
        // P4-02 撤回幂等防重：已撤回消息不重复生成 RECALL 系统消息与分配新 seqNo
        if (MessageStatus.RECALL.code().equals(recallMessage.getStatus())) {
            return findExistingGroupRecallVo(recallMessage, member.getShowNickName());
        }
        // 同时条件更新暂存副本与数据库，防止并发重复撤回或批量落库 ACK 失败重试覆写旧状态
        boolean stagedUpdated = batchStore.updatePendingStatusIfNot(id, MessageStatus.RECALL.code());
        LambdaUpdateWrapper<GroupMessage> recallUpdate = Wrappers.lambdaUpdate();
        recallUpdate.eq(GroupMessage::getId, id)
                .ne(GroupMessage::getStatus, MessageStatus.RECALL.code())
                .set(GroupMessage::getStatus, MessageStatus.RECALL.code());
        boolean dbUpdated = this.update(recallUpdate);
        if (!stagedUpdated && !dbUpdated) {
            return findExistingGroupRecallVo(recallMessage, member.getShowNickName());
        }
        recallMessage.setStatus(MessageStatus.RECALL.code());
        // 生成一条撤回消息
        String recallTip = String.format("%s 撤回了一条消息", member.getShowNickName());
        GroupMessage message = new GroupMessage();
        message.setLocalId(IdWorker.getIdStr());
        message.setStatus(MessageStatus.PENDING.code());
        message.setType(MessageType.RECALL.code());
        message.setGroupId(recallMessage.getGroupId());
        message.setSendId(session.getUserId());
        message.setSendNickName(member.getShowNickName());
        message.setReceipt(false);
        message.setReceiptOk(false);
        HashMap contentMap = new HashMap();
        contentMap.put("id", id);
        contentMap.put("tip", recallTip);
        message.setContent(JSON.toJSONString(contentMap));
        message.setSendTime(new Date());
        // 原子分配消息 id 与群内 seq_no 并写入批量暂存区
        saveMessage(message);
        BenchRuntimeConfig.maybeDelayBeforeKafka();
        // 群发
        List<Long> userIds = groupMemberService.findUserIdsByGroupId(message.getGroupId());
        GroupMessageVO msgInfo = BeanUtils.copyProperties(message, GroupMessageVO.class);
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvIds(userIds);
        sendMessage.setRouteKey(RouteKeyUtil.groupRouteKey(message.getGroupId()));
        sendMessage.setData(msgInfo);
        imClient.sendGroupMessage(sendMessage);
        log.info("撤回群聊消息，发送id:{},群聊id:{},内容:{}", session.getUserId(), message.getGroupId(),
                message.getContent());
        return msgInfo;
    }

    private GroupMessageVO findExistingGroupRecallVo(GroupMessage recalled, String nickName) {
        GroupMessageVO vo = new GroupMessageVO();
        vo.setGroupId(recalled.getGroupId());
        vo.setSendId(recalled.getSendId());
        vo.setSendNickName(nickName);
        vo.setType(MessageType.RECALL.code());
        vo.setStatus(MessageStatus.RECALL.code());
        vo.setSendTime(recalled.getSendTime());
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.put("id", recalled.getId());
        contentMap.put("tip", String.format("%s 撤回了一条消息", nickName));
        vo.setContent(JSON.toJSONString(contentMap));
        return vo;
    }

    @Override
    public List<GroupMessageVO> loadOffineMessage(Long minId) {
        batchStore.flushPending();
        long time = System.currentTimeMillis();
        UserSession session = SessionContext.getSession();
        List<GroupMessage> messages = new ArrayList<>();
        // 查询用户加入的群组
        List<GroupMember> members = groupMemberService.findByUserId(session.getUserId());
        Set<Long> groupIds = members.stream().map(GroupMember::getGroupId).collect(Collectors.toSet());
        // 只能拉取最近N天的消息：
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        // 先把时间窗口映射为 id 下界（窗口外最后一条 id），主查询走主键范围
        Long finalMinId = Math.max(minId, findOfflineTimeWindowBoundId(minDate));
        if (!groupIds.isEmpty()) {
            LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
            wrapper.gt(finalMinId > 0, GroupMessage::getId, finalMinId);
            wrapper.in(GroupMessage::getGroupId, groupIds);
            wrapper.orderByDesc(GroupMessage::getId);
            wrapper.last("limit " + Constant.MAX_OFFLINE_MESSAGE_SIZE);
            messages = this.list(wrapper);
        }
        // 保证每个会话至少会拉到一条消息
        if (messages.size() >= Constant.MAX_OFFLINE_MESSAGE_SIZE) {
            messages = appendLastMessageInConversation(groupIds, messages, finalMinId);
        }
        // 查询退群前的消息
        Date minQuitTime = minDate;
        if (minId > 0) {
            // 如果某个群的退群时间大于起始消息的发送时间，那消息是不用推送的，过滤掉
            GroupMessage message = this.getById(minId);
            if (!Objects.isNull(message) && message.getSendTime().compareTo(minDate) > 0) {
                minQuitTime = message.getSendTime();
            }
        }
        List<GroupMessage> quitMessages = Collections.synchronizedList(new ArrayList<>());
        List<GroupMember> quitMembers = groupMemberService.findQuitMembers(session.getUserId(), minQuitTime);
        quitMembers.parallelStream().forEach(quitMember -> {
            LambdaQueryWrapper<GroupMessage> quitWrapper = Wrappers.lambdaQuery();
            quitWrapper.gt(finalMinId > 0, GroupMessage::getId, finalMinId);
            quitWrapper.between(GroupMessage::getSendTime, minDate, quitMember.getQuitTime());
            quitWrapper.eq(GroupMessage::getGroupId, quitMember.getGroupId());
            quitWrapper.orderByDesc(GroupMessage::getId);
            quitWrapper.last("limit 100");
            List<GroupMessage> groupMessages = this.list(quitWrapper);
            quitMessages.addAll(groupMessages);
        });
        messages.addAll(quitMessages);
        members.addAll(quitMembers);
        // 已经删除的消息
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatType(session.getUserId(), ChatType.GROUP.getCode());
        // 整个会话删掉的消息就不再推送了
        messages = messages.stream().filter(m -> !isDeleteChat(m, deletions)).collect(Collectors.toList());
        // 转成map方便提取
        Map<Long, GroupMember> groupMemberMap = CollStreamUtil.toIdentityMap(members, GroupMember::getGroupId);
        // 批量加载用户各群的多次进退群区间（避免逐群 N+1 查询）
        Map<Long, List<GroupMemberInterval>> rawIntervalsByGroup = groupMemberIntervalService == null
                ? Collections.emptyMap()
                : groupMemberIntervalService.findByUserIdAndGroupIds(session.getUserId(), groupMemberMap.keySet());
        // 通过群聊对消息进行分组
        Map<Long, List<GroupMessage>> messageGroupMap =
                messages.stream().collect(Collectors.groupingBy(GroupMessage::getGroupId));
        List<GroupMessageVO> vos = new LinkedList<>();
        for (Map.Entry<Long, List<GroupMessage>> entry : messageGroupMap.entrySet()) {
            Long groupId = entry.getKey();
            List<GroupMessage> groupMessages = entry.getValue();
            GroupMember member = groupMemberMap.get(groupId);
            List<TimeIntervalUtil.TimeInterval> visibleIntervals =
                    resolveVisibleIntervals(member, rawIntervalsByGroup.get(groupId), minDate);
            // 填充消息状态（缓存缺失时自动回源 im_group_read_position）
            long readedMaxId = readPositionStore.getGroupReadedMaxId(groupId, session.getUserId());
            Map<Long, Long> maxIdMap = null;
            for (GroupMessage m : groupMessages) {
                // 按多次进退群合并后的可见时间区间过滤（排除未在群期间发送的消息）
                if (!TimeIntervalUtil.contains(visibleIntervals, m.getSendTime())) {
                    continue;
                }
                // 组装vo
                GroupMessageVO vo = convert(m);
                // 标记已经删除的消息
                vo.setDeleted(isDeleteMessage(m, deletions));
                // 填充状态
                if (MessageStatus.PENDING.code().equals(m.getStatus()) && readedMaxId >= m.getId()) {
                    vo.setStatus(MessageStatus.READED.code());
                }
                // 针对回执消息填充已读人数
                if (m.getReceipt() && m.getSendId().equals(session.getUserId())) {
                    if (Objects.isNull(maxIdMap)) {
                        maxIdMap = readPositionStore.getGroupReadPositions(groupId);
                    }
                    int count = getReadedUserIds(maxIdMap, m.getId(), m.getSendId()).size();
                    vo.setReadedCount(count);
                }
                vos.add(vo);
            }
        }
        log.info("拉取离线群聊消息,用户id:{},数量:{},耗时:{},minId:{}", session.getUserId(), vos.size(),
                System.currentTimeMillis() - time, minId);
        // 排序
        return vos.stream().sorted(Comparator.comparing(GroupMessageVO::getId)).collect(Collectors.toList());
    }

    @Override
    public void readedMessage(Long groupId, Long messageId) {
        UserSession session = SessionContext.getSession();
        // 如果前端没有传消息id,取出最后一条消息id
        if (Objects.isNull(messageId)) {
            messageId = findMaxMessageId(groupId);
            if (messageId < 0) {
                return;
            }
        }
        // Redis Lua 原子推进群已读游标，同时登记异步落库与群回执时间窗合并刷新
        ReadPositionStore.AdvanceResult advance = readPositionStore.advanceGroupPosition(
                groupId, session.getUserId(), messageId);
        if (!advance.advanced()) {
            return;
        }
        // 仅在游标真正推进后，推送消息给自己的其他终端,同步清空会话列表中的未读数量
        GroupMessageVO msgInfo = new GroupMessageVO();
        msgInfo.setType(MessageType.READED.code());
        msgInfo.setSendTime(new Date());
        msgInfo.setSendId(session.getUserId());
        msgInfo.setGroupId(groupId);
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setSendToSelf(true);
        sendMessage.setData(msgInfo);
        sendMessage.setSendResult(false);
        imClient.sendGroupMessage(sendMessage);
    }

    /**
     * 后台按时间窗口（300ms）合并刷新群回执已读人数：
     * 同一群短时间内大量成员已读只触发 1 次 DB 查询 + 1 次全群游标读取 + 每条回执消息 1 次汇总推送。
     */
    @Scheduled(fixedDelay = 300)
    public void flushGroupReceiptPushes() {
        List<ReadPositionStore.ReceiptWindow> windows = readPositionStore.popPendingGroupReceipts();
        if (windows.isEmpty()) {
            return;
        }
        for (ReadPositionStore.ReceiptWindow window : windows) {
            try {
                processGroupReceiptWindow(window);
            } catch (Exception e) {
                log.error("合并推送群回执失败, groupId={}, range={}:{}", window.groupId(),
                        window.minOldId(), window.maxNewId(), e);
            }
        }
    }

    void processGroupReceiptWindow(ReadPositionStore.ReceiptWindow window) {
        // 若回执窗口内仍有刚发出但尚未刷盘的群消息，先排空暂存区再查库，避免漏算回执人数
        Long minPendingId = batchStore.findMinPendingId();
        if (minPendingId != null && minPendingId <= window.maxNewId()) {
            batchStore.flushPending();
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, window.groupId());
        wrapper.gt(GroupMessage::getId, window.minOldId());
        wrapper.le(GroupMessage::getId, window.maxNewId());
        wrapper.ne(GroupMessage::getStatus, MessageStatus.RECALL.code());
        wrapper.eq(GroupMessage::getReceipt, true);
        wrapper.eq(GroupMessage::getReceiptOk, false);
        wrapper.orderByDesc(GroupMessage::getId);
        wrapper.last("limit 20");
        List<GroupMessage> receiptMessages = this.list(wrapper);
        if (CollectionUtil.isEmpty(receiptMessages)) {
            return;
        }
        List<Long> userIds = groupMemberService.findUserIdsByGroupId(window.groupId());
        Map<Long, Long> maxIdMap = readPositionStore.getGroupReadPositions(window.groupId());
        for (GroupMessage receiptMessage : receiptMessages) {
            int readedCount = getReadedUserIds(maxIdMap, receiptMessage.getId(), receiptMessage.getSendId()).size();
            // 如果所有人都已读，记录回执消息完成标记
            if (readedCount >= userIds.size() - 1) {
                receiptMessage.setReceiptOk(true);
                this.updateById(receiptMessage);
            }
            // 推送给回执消息发送方，更新已读人数
            GroupMessageVO msgInfo = new GroupMessageVO();
            msgInfo.setId(receiptMessage.getId());
            msgInfo.setLocalId(receiptMessage.getLocalId());
            msgInfo.setGroupId(window.groupId());
            msgInfo.setReadedCount(readedCount);
            msgInfo.setReceiptOk(receiptMessage.getReceiptOk());
            msgInfo.setType(MessageType.RECEIPT.code());
            IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
            sendMessage.setSender(new IMUserInfo(0L, 0));
            sendMessage.setRecvIds(List.of(receiptMessage.getSendId()));
            sendMessage.setData(msgInfo);
            sendMessage.setSendToSelf(false);
            sendMessage.setSendResult(false);
            imClient.sendGroupMessage(sendMessage);
        }
    }

    @Override
    public List<Long> findReadedUsers(Long groupId, Long messageId) {
        UserSession session = SessionContext.getSession();
        GroupMessage message = this.getById(messageId);
        if (Objects.isNull(message)) {
            message = batchStore.findPending(messageId);
        }
        if (Objects.isNull(message)) {
            throw new GlobalException("消息不存在");
        }
        // 是否在群聊里面
        GroupMember member = groupMemberService.findByGroupAndUserId(groupId, session.getUserId());
        if (Objects.isNull(member) || member.getQuit()) {
            throw new GlobalException("您已不在群聊里面");
        }
        // 一次获取所有用户的已读位置（缓存缺失时自动回源 DB）
        Map<Long, Long> maxIdMap = readPositionStore.getGroupReadPositions(groupId);
        // 返回已读用户的id集合
        return getReadedUserIds(maxIdMap, message.getId(), message.getSendId());
    }

    @Override
    public List<GroupMessageVO> loadHistoryMessage(GroupMessageHistoryDTO dto) {
        batchStore.flushPending();
        UserSession session = SessionContext.getSession();
        GroupMember member = groupMemberService.findByGroupAndUserId(dto.getGroupId(), session.getUserId());
        if (Objects.isNull(member)) {
            throw new GlobalException("您已不在群聊里面");
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, dto.getGroupId());
        if (CollectionUtil.isNotEmpty(dto.getLocalIds())) {
            wrapper.in(GroupMessage::getLocalId, dto.getLocalIds());
        } else if (CollectionUtil.isNotEmpty(dto.getSeqNos())) {
            wrapper.in(GroupMessage::getSeqNo, dto.getSeqNos());
        } else if (!Objects.isNull(dto.getMaxSeqNo()) && !Objects.isNull(dto.getMinSeqNo())) {
            wrapper.between(GroupMessage::getSeqNo, dto.getMinSeqNo(), dto.getMaxSeqNo());
        }
        // 多次进退群多段不连续可见时间区间裁剪（同时叠加60天保留期下界）
        Date retentionMinDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        List<TimeIntervalUtil.TimeInterval> visibleIntervals =
                resolveVisibleIntervals(dto.getGroupId(), session.getUserId(), member, retentionMinDate);
        if (visibleIntervals.isEmpty()) {
            return new ArrayList<>();
        }
        applyVisibleIntervalsPredicate(wrapper, visibleIntervals);
        wrapper.orderByAsc(GroupMessage::getSeqNo);
        wrapper.last("limit 100");
        List<GroupMessage> messages = this.list(wrapper);
        if (CollectionUtil.isEmpty(messages)) {
            return new ArrayList<>();
        }
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatIdAndType(session.getUserId(), ChatType.GROUP.getCode(), dto.getGroupId());
        // 整个会话删掉的消息与非在群区间的消息均不再推送
        messages = messages.stream()
                .filter(m -> TimeIntervalUtil.contains(visibleIntervals, m.getSendTime()))
                .filter(m -> !isDeleteChat(m, deletions))
                .collect(Collectors.toList());
        return toMessageVOs(messages, dto.getGroupId(), session.getUserId(), deletions);
    }

    @Override
    public MessageSyncVO<GroupMessageVO> syncMessages(GroupMessageSyncDTO dto) {
        long syncStartNanos = System.nanoTime();
        UserSession session = SessionContext.getSession();
        BenchRuntimeConfig.recordSyncArrival();
        if (observabilityMetrics != null) {
            observabilityMetrics.observeGroupSyncArrival(dto.getGroupId(), System.currentTimeMillis());
        }
        try {
            rateLimiter.checkMessageSync(session.getUserId());
            rateLimiter.checkGroupSync(dto.getGroupId());
        } catch (GlobalException e) {
            BenchRuntimeConfig.recordSyncRateLimited();
            if (observabilityMetrics != null) {
                observabilityMetrics.recordSyncRequest("group", "rate_limited", System.nanoTime() - syncStartNanos);
            }
            throw e;
        }
        if (BenchRuntimeConfig.FAULT_ENABLED) {
            maybeInjectSyncFault();
        }
        BenchRuntimeConfig.recordSyncAccepted();
        GroupMember member = groupMemberService.findByGroupAndUserId(dto.getGroupId(), session.getUserId());
        if (Objects.isNull(member)) {
            throw new GlobalException("您已不在群聊里面");
        }
        Date retentionMinDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        List<TimeIntervalUtil.TimeInterval> visibleIntervals =
                resolveVisibleIntervals(dto.getGroupId(), session.getUserId(), member, retentionMinDate);
        boolean quit = Boolean.TRUE.equals(member.getQuit());
        Date maxDate = TimeIntervalUtil.latestQuit(visibleIntervals);
        if (maxDate == null && quit) {
            maxDate = member.getQuitTime();
        }
        long serverMaxSeqNo = (quit && maxDate != null)
                ? findMaxSeqNoBefore(dto.getGroupId(), maxDate)
                : findMaxSeqNo(dto.getGroupId());
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatIdAndType(session.getUserId(), ChatType.GROUP.getCode(),
                        dto.getGroupId());
        Long maxDeleteChatMsgId = findMaxDeleteChatMessageId(deletions, dto.getGroupId());
        boolean needBaseline = Boolean.TRUE.equals(dto.getIncludeBaseline()) || dto.getFromSeqNo() == null;
        boolean confirmed = true;
        boolean flushedOnce = false;
        Long syncStartSeqNo = null;
        if (needBaseline) {
            if (serverMaxSeqNo <= 0) {
                syncStartSeqNo = 1L;
            } else if (visibleIntervals.isEmpty()) {
                syncStartSeqNo = serverMaxSeqNo + 1;
            } else {
                boolean hadPending = batchStore.hasPending();
                GroupMessage firstVisible = findFirstVisibleMessage(dto.getGroupId(), visibleIntervals, maxDeleteChatMsgId);
                if (firstVisible == null && (hadPending || batchStore.hasPending())) {
                    try {
                        BenchRuntimeConfig.recordSyncFlushPending();
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordSyncFlushPending("group");
                        }
                        if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.failSyncFlush) {
                            throw new IllegalStateException("bench injected flushPending failure");
                        }
                        batchStore.flushPending();
                        flushedOnce = true;
                        firstVisible = findFirstVisibleMessage(dto.getGroupId(), visibleIntervals, maxDeleteChatMsgId);
                    } catch (Exception e) {
                        log.warn("群聊基线同步刷盘失败，暂不确认跳过区间,groupId:{}", dto.getGroupId(), e);
                        confirmed = false;
                    }
                }
                if (firstVisible != null && firstVisible.getSeqNo() != null) {
                    syncStartSeqNo = firstVisible.getSeqNo();
                } else if (confirmed) {
                    syncStartSeqNo = serverMaxSeqNo + 1;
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
            if (skipUpper >= queryStart) {
                prefixSkips.add(new SeqRangeVO(queryStart, skipUpper));
            }
            queryStart = syncStartSeqNo;
        }
        if (serverMaxSeqNo <= 0 || queryStart > requestedEnd) {
            MessageSyncVO<GroupMessageVO> empty = new MessageSyncVO<>();
            empty.setMessages(new ArrayList<>());
            List<SeqRangeVO> mergedPrefix = SeqRangeUtil.merge(prefixSkips, null);
            empty.setSkipRanges(mergedPrefix);
            empty.setSyncStartSeqNo(syncStartSeqNo);
            empty.setServerMaxSeqNo(serverMaxSeqNo);
            empty.setHasMore(false);
            empty.setNextSeqNo(Math.max(queryStart, requestedEnd));
            empty.setConfirmed(confirmed);
            if (observabilityMetrics != null) {
                observabilityMetrics.recordSyncSkipRanges("group", mergedPrefix.size());
                observabilityMetrics.recordSyncRequest("group", confirmed ? "accepted" : "unconfirmed",
                        System.nanoTime() - syncStartNanos);
            }
            return empty;
        }
        long queryEnd = Math.min(requestedEnd, queryStart + limit - 1);
        boolean hasMore = queryEnd < requestedEnd;
        boolean hadPendingBeforeQuery = !flushedOnce && batchStore.hasPending();
        List<GroupMessage> rawMessages = listBySeqRange(dto.getGroupId(), queryStart, queryEnd);
        Map<Long, GroupMessage> bySeq = indexBySeqNo(rawMessages);
        long expectedCount = queryEnd - queryStart + 1;
        if (bySeq.size() < expectedCount && (hadPendingBeforeQuery || batchStore.hasPending())) {
            try {
                BenchRuntimeConfig.recordSyncFlushPending();
                if (observabilityMetrics != null) {
                    observabilityMetrics.recordSyncFlushPending("group");
                }
                if (BenchRuntimeConfig.FAULT_ENABLED && BenchRuntimeConfig.failSyncFlush) {
                    throw new IllegalStateException("bench injected flushPending failure");
                }
                batchStore.flushPending();
                flushedOnce = true;
                rawMessages = listBySeqRange(dto.getGroupId(), queryStart, queryEnd);
                bySeq = indexBySeqNo(rawMessages);
            } catch (Exception e) {
                log.warn("群聊缺口补拉刷盘失败，暂不确认缺失序号可跳过,groupId:{},range:[{},{}]",
                        dto.getGroupId(), queryStart, queryEnd, e);
                confirmed = false;
            }
        }
        List<GroupMessage> visibleMessages = new ArrayList<>();
        List<Long> skippableSeqNos = new ArrayList<>();
        for (long seq = queryStart; seq <= queryEnd; seq++) {
            GroupMessage m = bySeq.get(seq);
            if (m == null) {
                if (confirmed) {
                    skippableSeqNos.add(seq);
                }
                continue;
            }
            // 多段进退群可见区间校验：退群空窗期或早于保留期的消息自动记入 skipRanges
            boolean invisibleByInterval = m.getSendTime() != null
                    && !TimeIntervalUtil.contains(visibleIntervals, m.getSendTime());
            if (invisibleByInterval || isDeleteChat(m, deletions)) {
                skippableSeqNos.add(seq);
            } else {
                visibleMessages.add(m);
            }
        }
        MessageSyncVO<GroupMessageVO> result = new MessageSyncVO<>();
        result.setMessages(toMessageVOs(visibleMessages, dto.getGroupId(), session.getUserId(), deletions));
        List<SeqRangeVO> mergedSkips = SeqRangeUtil.merge(prefixSkips, skippableSeqNos);
        result.setSkipRanges(mergedSkips);
        result.setSyncStartSeqNo(syncStartSeqNo);
        result.setServerMaxSeqNo(serverMaxSeqNo);
        result.setHasMore(hasMore);
        result.setNextSeqNo(hasMore ? queryEnd + 1 : queryEnd);
        result.setConfirmed(confirmed);
        if (observabilityMetrics != null) {
            observabilityMetrics.recordSyncSkipRanges("group", mergedSkips.size());
            observabilityMetrics.recordSyncRequest("group", confirmed ? "accepted" : "unconfirmed",
                    System.nanoTime() - syncStartNanos);
        }
        return result;
    }

    @Override
    public Map<Long, Long> findMaxSeqNos(List<Long> groupIds) {
        if (CollectionUtil.isEmpty(groupIds)) {
            return Collections.emptyMap();
        }
        UserSession session = SessionContext.getSession();
        List<Long> uniqueIds = groupIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, GroupMember> memberMap = new HashMap<>();
        if (uniqueIds.size() == 1) {
            GroupMember member = groupMemberService.findByGroupAndUserId(uniqueIds.get(0), session.getUserId());
            if (member != null) {
                memberMap.put(uniqueIds.get(0), member);
            }
        } else {
            List<GroupMember> activeMembers = groupMemberService.findByUserId(session.getUserId());
            if (activeMembers != null) {
                for (GroupMember m : activeMembers) {
                    memberMap.put(m.getGroupId(), m);
                }
            }
            for (Long gid : uniqueIds) {
                if (!memberMap.containsKey(gid)) {
                    GroupMember member = groupMemberService.findByGroupAndUserId(gid, session.getUserId());
                    if (member != null) {
                        memberMap.put(gid, member);
                    }
                }
            }
        }
        List<Long> activeGroupIds = new ArrayList<>();
        Map<Long, Long> result = new LinkedHashMap<>();
        for (Long gid : uniqueIds) {
            GroupMember member = memberMap.get(gid);
            if (member == null) {
                continue;
            }
            if (Boolean.TRUE.equals(member.getQuit()) && member.getQuitTime() != null) {
                result.put(gid, Math.max(0L, findMaxSeqNoBefore(gid, member.getQuitTime())));
            } else {
                activeGroupIds.add(gid);
                result.put(gid, 0L);
            }
        }
        if (!activeGroupIds.isEmpty()) {
            List<String> seqKeys = activeGroupIds.stream()
                    .map(gid -> StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_SEQ, gid))
                    .collect(Collectors.toList());
            List<Long> cached = batchStore.multiGetSeqValues(seqKeys);
            for (int i = 0; i < activeGroupIds.size(); i++) {
                Long gid = activeGroupIds.get(i);
                Long cachedSeq = i < cached.size() ? cached.get(i) : null;
                long maxSeq = cachedSeq != null ? cachedSeq : findMaxSeqNoFromDb(gid);
                result.put(gid, Math.max(0L, maxSeq));
            }
        }
        return result;
    }

    private List<GroupMessageVO> toMessageVOs(List<GroupMessage> messages, Long groupId, Long userId,
                                              List<MessageDeletion> deletions) {
        if (CollectionUtil.isEmpty(messages)) {
            return new ArrayList<>();
        }
        // 填充消息状态（缓存缺失时自动回源 DB）
        long readedMaxId = readPositionStore.getGroupReadedMaxId(groupId, userId);
        Map<Long, Long> maxIdMap = readPositionStore.getGroupReadPositions(groupId);
        List<GroupMessageVO> vos = new ArrayList<>(messages.size());
        for (GroupMessage m : messages) {
            GroupMessageVO vo = convert(m);
            // 标记已经删除的消息
            vo.setDeleted(isDeleteMessage(m, deletions));
            // 填充状态
            if (MessageStatus.PENDING.code().equals(m.getStatus()) && readedMaxId >= m.getId()) {
                vo.setStatus(MessageStatus.READED.code());
            }
            // 回执消息填充已读人数
            if (Boolean.TRUE.equals(m.getReceipt()) && userId.equals(m.getSendId())) {
                int count = getReadedUserIds(maxIdMap, m.getId(), m.getSendId()).size();
                vo.setReadedCount(count);
            }
            vos.add(vo);
        }
        return vos;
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

    private List<GroupMessage> listBySeqRange(Long groupId, long startSeqNo, long endSeqNo) {
        BenchRuntimeConfig.recordSyncDbQuery();
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, groupId);
        wrapper.between(GroupMessage::getSeqNo, startSeqNo, endSeqNo);
        wrapper.orderByAsc(GroupMessage::getSeqNo);
        return this.list(wrapper);
    }

    private Map<Long, GroupMessage> indexBySeqNo(List<GroupMessage> messages) {
        Map<Long, GroupMessage> bySeq = new HashMap<>();
        if (messages == null) {
            return bySeq;
        }
        for (GroupMessage m : messages) {
            if (m.getSeqNo() != null) {
                bySeq.putIfAbsent(m.getSeqNo(), m);
            }
        }
        return bySeq;
    }

    private List<TimeIntervalUtil.TimeInterval> resolveVisibleIntervals(Long groupId, Long userId,
                                                                        GroupMember member, Date retentionMinDate) {
        List<GroupMemberInterval> raw = groupMemberIntervalService == null
                ? Collections.emptyList()
                : groupMemberIntervalService.findByGroupAndUserId(groupId, userId);
        return resolveVisibleIntervals(member, raw, retentionMinDate);
    }

    private List<TimeIntervalUtil.TimeInterval> resolveVisibleIntervals(GroupMember member,
                                                                        List<GroupMemberInterval> raw,
                                                                        Date retentionMinDate) {
        if (CollectionUtil.isNotEmpty(raw)) {
            return TimeIntervalUtil.mergeAndClip(raw, retentionMinDate);
        }
        if (member == null) {
            return Collections.emptyList();
        }
        GroupMemberInterval fallback = new GroupMemberInterval();
        fallback.setGroupId(member.getGroupId());
        fallback.setUserId(member.getUserId());
        fallback.setJoinTime(member.getCreatedTime());
        fallback.setQuitTime(Boolean.TRUE.equals(member.getQuit()) ? member.getQuitTime() : null);
        return TimeIntervalUtil.mergeAndClip(List.of(fallback), retentionMinDate);
    }

    private void applyVisibleIntervalsPredicate(LambdaQueryWrapper<GroupMessage> wrapper,
                                                List<TimeIntervalUtil.TimeInterval> intervals) {
        if (intervals.size() == 1) {
            TimeIntervalUtil.TimeInterval iv = intervals.get(0);
            if (iv.start() != null) {
                wrapper.ge(GroupMessage::getSendTime, iv.start());
            }
            if (iv.end() != null) {
                wrapper.le(GroupMessage::getSendTime, iv.end());
            }
            return;
        }
        wrapper.and(outer -> {
            for (int i = 0; i < intervals.size(); i++) {
                TimeIntervalUtil.TimeInterval iv = intervals.get(i);
                if (i > 0) {
                    outer.or();
                }
                outer.nested(seg -> {
                    if (iv.start() != null) {
                        seg.ge(GroupMessage::getSendTime, iv.start());
                    }
                    if (iv.end() != null) {
                        seg.le(GroupMessage::getSendTime, iv.end());
                    }
                });
            }
        });
    }

    private GroupMessage findFirstVisibleMessage(Long groupId, List<TimeIntervalUtil.TimeInterval> visibleIntervals,
                                                 Long maxDeleteChatMsgId) {
        if (CollectionUtil.isEmpty(visibleIntervals)) {
            return null;
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(GroupMessage::getSeqNo);
        wrapper.eq(GroupMessage::getGroupId, groupId);
        applyVisibleIntervalsPredicate(wrapper, visibleIntervals);
        if (maxDeleteChatMsgId != null) {
            wrapper.gt(GroupMessage::getId, maxDeleteChatMsgId);
        }
        wrapper.orderByAsc(GroupMessage::getSeqNo);
        wrapper.last("limit 1");
        return this.getOne(wrapper);
    }

    long findMaxSeqNo(Long groupId) {
        String seqKey = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_SEQ, groupId);
        Long cached = batchStore.getSeqValue(seqKey);
        if (cached != null) {
            return cached;
        }
        return findMaxSeqNoFromDb(groupId);
    }

    long findMaxSeqNoFromDb(Long groupId) {
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(GroupMessage::getSeqNo);
        wrapper.eq(GroupMessage::getGroupId, groupId);
        wrapper.orderByDesc(GroupMessage::getSeqNo);
        wrapper.last("limit 1");
        GroupMessage lastMessage = this.getOne(wrapper);
        if (lastMessage != null && lastMessage.getSeqNo() != null) {
            return lastMessage.getSeqNo();
        }
        Long archivedSeqNo = selectArchivedMaxSeqNo(groupId);
        return archivedSeqNo != null ? archivedSeqNo : 0L;
    }

    long findMaxSeqNoBefore(Long groupId, Date quitTime) {
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(GroupMessage::getSeqNo);
        wrapper.eq(GroupMessage::getGroupId, groupId);
        wrapper.le(GroupMessage::getSendTime, quitTime);
        wrapper.orderByDesc(GroupMessage::getSeqNo);
        wrapper.last("limit 1");
        GroupMessage lastMessage = this.getOne(wrapper);
        return (lastMessage != null && lastMessage.getSeqNo() != null) ? lastMessage.getSeqNo() : 0L;
    }

    Long selectArchivedMaxSeqNo(Long groupId) {
        return baseMapper == null ? null : baseMapper.selectArchivedMaxSeqNo(groupId);
    }

    private Long findMaxDeleteChatMessageId(List<MessageDeletion> deletions, Long groupId) {
        if (CollectionUtil.isEmpty(deletions)) {
            return null;
        }
        Long maxId = null;
        for (MessageDeletion deletion : deletions) {
            if (groupId.equals(deletion.getChatId())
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
        messageDeletionService.deleteByMessage(session.getUserId(), ChatType.GROUP.getCode(), dto.getChatId(),
                dto.getMessageIds());
    }

    @Override
    public void deleteChat(ChatDeleteDTO dto) {
        UserSession session = SessionContext.getSession();
        // 获取会话中最后一条消息
        Long maxMessageId = findMaxMessageId(dto.getChatId());
        if (maxMessageId < 0) {
            return;
        }
        // 保存删除记录
        messageDeletionService.deleteByChat(session.getUserId(), ChatType.GROUP.getCode(), dto.getChatId(),
                maxMessageId);
    }

    /**
     * 消息 ID、群内序列号、群最大 ID 在同一段 Lua 中分配，同一群内两者顺序天然一致，无需群级分布式锁。
     */
    @Override
    public void saveMessage(GroupMessage message) {
        if (StrUtil.isEmpty(message.getLocalId())) {
            message.setLocalId(IdWorker.getIdStr());
        }
        if (Objects.isNull(message.getReceipt())) {
            message.setReceipt(false);
        }
        if (Objects.isNull(message.getReceiptOk())) {
            message.setReceiptOk(false);
        }
        Long groupId = message.getGroupId();
        String seqKey = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_SEQ, groupId);
        String maxIdKey = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_ID, groupId);
        if (BenchRuntimeConfig.GROUP_LEGACY_LOCK) {
            // 仅压测对照实验组 A 使用：还原 58be3e1f 群级分布式锁 + 同步单条写库路径
            saveMessageLegacyLock(message, groupId, seqKey, maxIdKey);
            return;
        }
        batchStore.enqueueNew(message, seqKey, maxIdKey,
                TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                () -> initSeqNo(groupId, seqKey));
    }

    private void saveMessageLegacyLock(GroupMessage message, Long groupId, String seqKey, String maxIdKey) {
        RLock lock = redissonClient.getLock(StrUtil.join(":", RedisKey.IM_LOCK_GROUP_MESSAGE_SAVE, groupId));
        lock.lock();
        try {
            if (!batchStore.hasSeqKey(seqKey)) {
                initSeqNo(groupId, seqKey);
            }
            Long nextSeq = batchStore.incrementSeq(seqKey);
            message.setSeqNo(nextSeq);
            this.save(message);
            redisTemplate.opsForValue().set(maxIdKey, message.getId(), Constant.MAX_OFFLINE_MESSAGE_DAYS, TimeUnit.DAYS);
        } finally {
            lock.unlock();
        }
    }

    private List<Long> getReadedUserIds(Map<Long, Long> maxIdMap, Long messageId, Long sendId) {
        List<Long> userIds = new LinkedList<>();
        maxIdMap.forEach((userId, maxId) -> {
            // 发送者不计入已读人数
            if (!sendId.equals(userId) && maxId >= messageId) {
                userIds.add(userId);
            }
        });
        return userIds;
    }

    private void validMessage(GroupMessageDTO dto) {
        // 业务卡片只能由服务端在私聊中生成
        if (MessageType.HOUSE_CARD.code().equals(dto.getType()) || MessageType.APPOINTMENT_CARD.code().equals(dto.getType())
            || MessageType.CONTRACT_CARD.code().equals(dto.getType())) {
            throw new GlobalException("不支持发送该类型的消息");
        }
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

    /**
     * 群聊序列号缓存缺失时，从库里的最大序号恢复（只写入当前最大值，下一条由 Lua 自增得到）
     */
    private void initSeqNo(Long groupId, String key) {
        // 按群粒度加锁，避免缓存冷启动时不同群在单把全局锁上串行排队
        RLock lock = redissonClient.getLock(StrUtil.join(":", RedisKey.IM_LOCK_GROUP_MESSAGE_MAX_SEQ, groupId));
        lock.lock();
        try {
            if (batchStore.hasSeqKey(key)) {
                return;
            }
            LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
            wrapper.eq(GroupMessage::getGroupId, groupId);
            wrapper.orderByDesc(GroupMessage::getSeqNo);
            wrapper.last("limit 1");
            GroupMessage lastMessage = this.getOne(wrapper);
            long seqNo = 0L;
            if (!Objects.isNull(lastMessage) && !Objects.isNull(lastMessage.getSeqNo())) {
                seqNo = lastMessage.getSeqNo();
            } else {
                // 群消息可能已全部归档，序号必须接着归档表继续，否则会与历史消息重复
                Long archivedSeqNo = baseMapper.selectArchivedMaxSeqNo(groupId);
                if (!Objects.isNull(archivedSeqNo)) {
                    seqNo = archivedSeqNo;
                }
            }
            batchStore.initSeqIfAbsent(key, seqNo);
        } finally {
            lock.unlock();
        }
    }

    Long findMaxMessageId(Long groupId) {
        String key = StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_ID, groupId);
        Object id = redisTemplate.opsForValue().get(key);
        if (!Objects.isNull(id)) {
            return Long.parseLong(id.toString());
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMessage::getGroupId, groupId);
        wrapper.orderByDesc(GroupMessage::getId);
        wrapper.last("limit 1");
        GroupMessage message = this.getOne(wrapper);
        if (!Objects.isNull(message)) {
            redisTemplate.opsForValue().set(key, message.getId());
            return message.getId();
        }
        return -1L;
    }

    private String buildMaxMessageIdKey(Long groupId) {
        return StrUtil.join(":", RedisKey.IM_GROUP_MESSAGE_MAX_ID, groupId);
    }

    /**
     * 查询离线时间窗口外的最后一条消息 id，作为 id > bound 的下界。
     */
    private Long findOfflineTimeWindowBoundId(Date minDate) {
        String key = RedisKey.IM_GROUP_OFFLINE_TIME_MIN_ID;
        Object cached = redisTemplate.opsForValue().get(key);
        if (!Objects.isNull(cached)) {
            return Long.parseLong(cached.toString());
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.select(GroupMessage::getId);
        wrapper.le(GroupMessage::getSendTime, minDate);
        wrapper.orderByDesc(GroupMessage::getSendTime);
        wrapper.orderByDesc(GroupMessage::getId);
        wrapper.last("limit 1");
        GroupMessage message = this.getOne(wrapper);
        if (Objects.isNull(message)) {
            return 0L;
        }
        redisTemplate.opsForValue().set(key, message.getId(), 30, TimeUnit.MINUTES);
        return message.getId();
    }

    List<GroupMessage> appendLastMessageInConversation(Set<Long> groupIds, List<GroupMessage> messages, Long minId) {
        groupIds = new HashSet<>(groupIds);
        Set<Long> existIds = messages.stream().map(GroupMessage::getGroupId).collect(Collectors.toSet());
        // 移除已经拉到消息的会话
        groupIds.removeAll(existIds);
        if (groupIds.isEmpty()) {
            return messages;
        }
        List<String> keys = groupIds.stream().map(this::buildMaxMessageIdKey).collect(Collectors.toList());
        List<Object> maxMessageIds = redisTemplate.opsForValue().multiGet(keys);
        maxMessageIds =
                maxMessageIds.stream().filter(id -> !Objects.isNull(id) && Long.parseLong(id.toString()) > minId)
                        .collect(Collectors.toList());
        if (maxMessageIds.isEmpty()) {
            return messages;
        }
        LambdaQueryWrapper<GroupMessage> wrapper = Wrappers.lambdaQuery();
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        wrapper.ge(GroupMessage::getSendTime, minDate);
        wrapper.in(GroupMessage::getId, maxMessageIds);
        List<GroupMessage> lastMessages = this.list(wrapper);
        messages.addAll(lastMessages);
        return messages;
    }

    private Boolean isDeleteMessage(GroupMessage message, List<MessageDeletion> deletions) {
        return deletions.stream().anyMatch(deletion -> {
            if (!message.getGroupId().equals(deletion.getChatId())) {
                return false;
            }
            if (DeleteType.BY_MESSAGE.getCode().equals(deletion.getDeleteType())) {
                return message.getId().equals(deletion.getMessageId());
            }
            return false;
        });
    }

    private Boolean isDeleteChat(GroupMessage message, List<MessageDeletion> deletions) {
        return deletions.stream().anyMatch(deletion -> {
            if (!message.getGroupId().equals(deletion.getChatId())) {
                return false;
            }
            if (DeleteType.BY_CHAT.getCode().equals(deletion.getDeleteType())) {
                return deletion.getMessageId() >= message.getId();
            }
            return false;
        });
    }

    private GroupMessageVO convert(GroupMessage message) {
        // 不填充无意义的字段，尽可能压缩报文体积
        GroupMessageVO vo = new GroupMessageVO();
        vo.setId(message.getId());
        vo.setSeqNo(message.getSeqNo());
        vo.setLocalId(message.getLocalId());
        vo.setGroupId(message.getGroupId());
        vo.setContent(message.getContent());
        vo.setSendTime(message.getSendTime());
        vo.setSendId(message.getSendId());
        vo.setSendNickName(message.getSendNickName());
        vo.setType(message.getType());
        vo.setStatus(message.getStatus());
        if (StrUtil.isNotEmpty(message.getAtUserIds())) {
            List<String> ids = CommaTextUtils.asList(message.getAtUserIds());
            vo.setAtUserIds(ids.stream().map(id -> Long.parseLong(id)).collect(Collectors.toList()));
        }
        if (Boolean.TRUE.equals(message.getReceipt())) {
            vo.setReceipt(message.getReceipt());
            vo.setReceiptOk(message.getReceiptOk());
            vo.setReadedCount(0);
        }
        return vo;
    }

}
