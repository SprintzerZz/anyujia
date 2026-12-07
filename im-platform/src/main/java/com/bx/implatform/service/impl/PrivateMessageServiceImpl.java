package com.bx.implatform.service.impl;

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
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.contant.Constant;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.ChatDeleteDTO;
import com.bx.implatform.dto.MessageDeleteDTO;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.dto.PrivateMessageHistoryDTO;
import com.bx.implatform.entity.MessageDeletion;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.ChatType;
import com.bx.implatform.enums.DeleteType;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.MessageDeletionService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.util.ConvUtil;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.time.DateUtils;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.aop.framework.AopContext;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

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

    @Override
    public PrivateMessageVO sendMessage(PrivateMessageDTO dto) {
        validMessage(dto);
        UserSession session = SessionContext.getSession();
        rateLimiter.checkPrivateMessage(session.getUserId());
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
        // 保存消息
        PrivateMessageServiceImpl proxy = (PrivateMessageServiceImpl) AopContext.currentProxy();
        proxy.saveMessage(message);
        // 推送消息
        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvId(vo.getRecvId());
        sendMessage.setSendToSelf(true);
        sendMessage.setData(vo);
        sendMessage.setSendResult(true);
        imClient.sendPrivateMessage(sendMessage);
        log.debug("发送私聊消息,发送id:{},接收id:{}", session.getUserId(), dto.getRecvId());
        return vo;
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
        if (System.currentTimeMillis() - recallMessage.getSendTime()
                .getTime() > IMConstant.ALLOW_RECALL_SECOND * 1000) {
            throw new GlobalException("消息已发送超过5分钟，无法撤回");
        }
        // 记录撤回提示语到扩展字段(用于前端展示)
        String recallTip = String.format("%s 撤回了一条消息", session.getNickName());
        recallMessage.setStatus(MessageStatus.RECALL.code());
        // A committed batch may still be in Redis if its acknowledgement failed.
        // Update both copies so a retry cannot restore the old state.
        batchStore.updatePendingStatus(id, MessageStatus.RECALL.code());
        this.updateById(recallMessage);
        // 生成一条撤回消息
        PrivateMessage message = new PrivateMessage();
        message.setLocalId(IdWorker.getIdStr());
        message.setConvKey(recallMessage.getConvKey());
        message.setSendId(session.getUserId());
        message.setStatus(MessageStatus.PENDING.code());
        message.setSendTime(new Date());
        message.setRecvId(recallMessage.getRecvId());
        message.setType(MessageType.RECALL.code());
        HashMap contentMap = new HashMap();
        contentMap.put("id", id);
        contentMap.put("tip", recallTip);
        message.setContent(JSON.toJSONString(contentMap));
        // 保存消息
        PrivateMessageServiceImpl proxy = (PrivateMessageServiceImpl) AopContext.currentProxy();
        proxy.saveMessage(message);
        // 推送消息
        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvId(vo.getRecvId());
        sendMessage.setData(vo);
        imClient.sendPrivateMessage(sendMessage);
        log.info("撤回私聊消息，发送id:{},接收id:{}，内容:{}", message.getSendId(), message.getRecvId(),
                message.getContent());
        return vo;
    }


    @Override
    public List<PrivateMessageVO> loadOfflineMessage(Long minId) {
        batchStore.flushPending();
        long time = System.currentTimeMillis();
        UserSession session = SessionContext.getSession();
        // 只能拉取最近N天的消息，先把时间窗口映射为 id 下界，主查询走 (recv_id,id)/(send_id,id) 索引范围
        Date minDate = DateUtils.addDays(new Date(), Math.toIntExact(-Constant.MAX_OFFLINE_MESSAGE_DAYS));
        Long finalMinId = Math.max(minId, findOfflineTimeWindowBoundId(minDate));
        // send_id = ? OR recv_id = ? 无法用单个索引按 id 倒序扫描，拆成两次查询再合并取最新的 N 条
        List<PrivateMessage> messages = new ArrayList<>(
                listOfflineMessages(PrivateMessage::getRecvId, session.getUserId(), finalMinId, minDate));
        messages.addAll(listOfflineMessages(PrivateMessage::getSendId, session.getUserId(), finalMinId, minDate));
        messages = messages.stream()
                .collect(Collectors.toMap(PrivateMessage::getId, Function.identity(), (a, b) -> a))
                .values().stream()
                .sorted(Comparator.comparing(PrivateMessage::getId).reversed())
                .limit(Constant.MAX_OFFLINE_MESSAGE_SIZE)
                .collect(Collectors.toList());
        // 保证每个会话至少会拉到一条消息
        if (messages.size() >= Constant.MAX_OFFLINE_MESSAGE_SIZE) {
            messages = appendLastMessageInConversation(messages, minId);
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
            updateWrapper.in(PrivateMessage::getId, messageIds);
            updateWrapper.set(PrivateMessage::getStatus, MessageStatus.DELIVERED.code());
            update(updateWrapper);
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
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setData(msgInfo);
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setSendToSelf(true);
        sendMessage.setSendResult(false);
        imClient.sendPrivateMessage(sendMessage);
        // 推送回执消息给对方，更新已读状态
        msgInfo = new PrivateMessageVO();
        msgInfo.setType(MessageType.RECEIPT.code());
        msgInfo.setSendId(session.getUserId());
        msgInfo.setRecvId(friendId);
        HashMap<String, Object> contentMap = new HashMap<>();
        contentMap.put("id", advance.newId());
        msgInfo.setContent(JSON.toJSONString(contentMap));
        sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(session.getUserId(), session.getTerminal()));
        sendMessage.setRecvId(friendId);
        sendMessage.setSendToSelf(false);
        sendMessage.setSendResult(false);
        sendMessage.setData(msgInfo);
        imClient.sendPrivateMessage(sendMessage);
        log.info("消息已读，接收方id:{},发送方id:{},游标:{}->{}", session.getUserId(), friendId,
                advance.oldId(), advance.newId());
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
    public List<PrivateMessageVO> loadHistoryMessage(PrivateMessageHistoryDTO dto) {
        batchStore.flushPending();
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
        // 叠加 Redis 最新私聊已读水位线（双方两个方向），保证异步刷库窗口内历史消息状态一致
        List<String> pairs = List.of(
                session.getUserId() + ":" + dto.getFriendId(),
                dto.getFriendId() + ":" + session.getUserId()
        );
        Map<String, Long> readPositions = readPositionStore.multiGetPrivatePositions(pairs);
        // 转换vo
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
                                                     Long minId, Date minDate) {
        LambdaQueryWrapper<PrivateMessage> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(userColumn, userId);
        wrapper.gt(PrivateMessage::getId, minId);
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

    List<PrivateMessage> appendLastMessageInConversation(List<PrivateMessage> messages, Long minId) {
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
