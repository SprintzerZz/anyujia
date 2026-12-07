package com.bx.implatform.service.impl;

import com.bx.implatform.util.RateLimiter;

import cn.hutool.core.collection.CollStreamUtil;
import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.imclient.IMClient;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.CommaTextUtils;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.ChatDeleteDTO;
import com.bx.implatform.dto.GroupMessageDTO;
import com.bx.implatform.dto.GroupMessageHistoryDTO;
import com.bx.implatform.dto.MessageDeleteDTO;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.GroupMessage;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.GroupMessageMapper;
import com.bx.implatform.service.GroupMemberService;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.GroupMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.time.DateUtils;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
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
    private static final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();

    @Override
    public GroupMessageVO sendMessage(GroupMessageDTO dto) {
        validMessage(dto);
        UserSession session = SessionContext.getSession();
        rateLimiter.checkGroupMessage(session.getUserId());
        GroupMember member = groupMemberService.findByGroupAndUserId(dto.getGroupId(), session.getUserId());
        // 是否在群聊里面
        if (Objects.isNull(member) || member.getQuit()) {
            throw new GlobalException("您已不在群聊里面，无法发送消息");
        }
        // 群聊成员列表
        List<Long> userIds = groupMemberService.findUserIdsByGroupId(dto.getGroupId());
        // 不用发给自己
        userIds = userIds.stream().filter(id -> !session.getUserId().equals(id)).collect(Collectors.toList());
        // 保存消息
        GroupMessage message = BeanUtils.copyProperties(dto, GroupMessage.class);
        message.setSendId(session.getUserId());
        message.setSendTime(new Date());
        message.setSendNickName(member.getShowNickName());
        message.setAtUserIds(CommaTextUtils.asText(dto.getAtUserIds()));
        message.setStatus(MessageStatus.PENDING.code());
        // 过滤内容中的敏感词
        if (MessageType.TEXT.code().equals(dto.getType())) {
            message.setContent(sensitiveFilterUtil.filter(dto.getContent()));
        }
        // 原子分配消息 id 与群内 seq_no 并写入批量暂存区
        saveMessage(message);
        // 群发
        GroupMessageVO vo = convert(message);
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvIds(userIds);
        sendMessage.setData(vo);
        imClient.sendGroupMessage(sendMessage);
        log.debug("发送群聊消息,发送id:{},群聊id:{}", session.getUserId(), dto.getGroupId());
        return vo;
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
        // 同时更新暂存副本与数据库，防止批量落库后 ACK 失败重试时覆写回旧状态
        recallMessage.setStatus(MessageStatus.RECALL.code());
        batchStore.updatePendingStatus(id, MessageStatus.RECALL.code());
        this.updateById(recallMessage);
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
        // 群发
        List<Long> userIds = groupMemberService.findUserIdsByGroupId(message.getGroupId());
        GroupMessageVO msgInfo = BeanUtils.copyProperties(message, GroupMessageVO.class);
        IMGroupMessage<GroupMessageVO> sendMessage = new IMGroupMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvIds(userIds);
        sendMessage.setData(msgInfo);
        imClient.sendGroupMessage(sendMessage);
        log.info("撤回群聊消息，发送id:{},群聊id:{},内容:{}", session.getUserId(), message.getGroupId(),
                message.getContent());
        return msgInfo;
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
        // 通过群聊对消息进行分组
        Map<Long, List<GroupMessage>> messageGroupMap =
                messages.stream().collect(Collectors.groupingBy(GroupMessage::getGroupId));
        List<GroupMessageVO> vos = new LinkedList<>();
        for (Map.Entry<Long, List<GroupMessage>> entry : messageGroupMap.entrySet()) {
            Long groupId = entry.getKey();
            List<GroupMessage> groupMessages = entry.getValue();
            // 填充消息状态（缓存缺失时自动回源 im_group_read_position）
            long readedMaxId = readPositionStore.getGroupReadedMaxId(groupId, session.getUserId());
            Map<Long, Long> maxIdMap = null;
            for (GroupMessage m : groupMessages) {
                // 排除加群之前的消息
                GroupMember member = groupMemberMap.get(m.getGroupId());
                if (DateUtil.compare(member.getCreatedTime(), m.getSendTime()) > 0) {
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
        // 退群后的消息不再拉取
        if (member.getQuit()) {
            wrapper.le(GroupMessage::getSendTime, member.getQuitTime());
        }
        // 进群前和60天前的消息都不再拉取
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        minDate = minDate.after(member.getCreatedTime()) ? minDate : member.getCreatedTime();
        wrapper.ge(GroupMessage::getSendTime, minDate);
        wrapper.orderByAsc(GroupMessage::getSeqNo);
        wrapper.last("limit 100");
        List<GroupMessage> messages = this.list(wrapper);
        if (CollectionUtil.isEmpty(messages)) {
            return new ArrayList<>();
        }
        List<MessageDeletion> deletions =
                messageDeletionService.findByChatIdAndType(session.getUserId(), ChatType.GROUP.getCode(), dto.getGroupId());
        // 整个会话删掉的消息就不再推送了
        messages = messages.stream().filter(m -> !isDeleteChat(m, deletions)).collect(Collectors.toList());
        // 填充消息状态（缓存缺失时自动回源 DB）
        long readedMaxId = readPositionStore.getGroupReadedMaxId(dto.getGroupId(), session.getUserId());
        Map<Long, Long> maxIdMap = readPositionStore.getGroupReadPositions(dto.getGroupId());
        List<GroupMessageVO> vos = new ArrayList<>();
        // 转换vo
        for (GroupMessage m : messages) {
            GroupMessageVO vo = convert(m);
            // 标记已经删除的消息
            vo.setDeleted(isDeleteMessage(m, deletions));
            // 填充状态
            if (MessageStatus.PENDING.code().equals(m.getStatus()) && readedMaxId >= m.getId()) {
                vo.setStatus(MessageStatus.READED.code());
            }
            // 回执消息填充已读人数
            if (m.getReceipt() && m.getSendId().equals(session.getUserId())) {
                int count = getReadedUserIds(maxIdMap, m.getId(), m.getSendId()).size();
                vo.setReadedCount(count);
            }
            vos.add(vo);
        }
        return vos;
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
        batchStore.enqueueNew(message, seqKey, maxIdKey,
                TimeUnit.DAYS.toSeconds(Constant.MAX_OFFLINE_MESSAGE_DAYS),
                () -> initSeqNo(groupId, seqKey));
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
