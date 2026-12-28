package com.bx.implatform.service.impl;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.bx.imclient.IMClient;
import com.bx.implatform.config.props.OfflinePushProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.Friend;
import com.bx.implatform.entity.Group;
import com.bx.implatform.entity.GroupMember;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.FriendMapper;
import com.bx.implatform.mapper.GroupMapper;
import com.bx.implatform.mapper.GroupMemberMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.service.PushDeviceService;
import com.bx.implatform.util.UniPushClient;
import com.bx.implatform.vo.GroupMessageVO;
import com.bx.implatform.vo.PrivateMessageVO;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 离线推送：接收方所有终端都不在线时，通过 uni-push 下发系统通知。
 * 推送在独立线程池执行，调用方（发送结果回调、HTTP 请求线程）不等待云函数响应
 */
@Slf4j
@Service
public class OfflinePushService {

    private static final long DEDUP_HOURS = 24;
    private static final int TEXT_PREVIEW_LENGTH = 60;
    private static final Long AT_ALL = -1L;
    private static final Map<Integer, String> PREVIEW_LABELS = Map.of(MessageType.IMAGE.code(), "[图片]",
            MessageType.FILE.code(), "[文件]", MessageType.AUDIO.code(), "[语音]", MessageType.VIDEO.code(), "[视频]",
            MessageType.HOUSE_CARD.code(), "[房源]", MessageType.APPOINTMENT_CARD.code(), "[预约看房]",
            MessageType.CONTRACT_CARD.code(), "[电子合同]");

    private final OfflinePushProperties properties;
    private final UniPushClient pushClient;
    private final PushDeviceService pushDeviceService;
    private final IMClient imClient;
    private final StringRedisTemplate redis;
    private final FriendMapper friendMapper;
    private final UserMapper userMapper;
    private final GroupMapper groupMapper;
    private final GroupMemberMapper groupMemberMapper;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(10_000), r -> {
                Thread thread = new Thread(r, "offline-push");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());

    public OfflinePushService(OfflinePushProperties properties, UniPushClient pushClient,
                              PushDeviceService pushDeviceService, @Lazy IMClient imClient, StringRedisTemplate redis,
                              FriendMapper friendMapper, UserMapper userMapper, GroupMapper groupMapper,
                              GroupMemberMapper groupMemberMapper) {
        this.properties = properties;
        this.pushClient = pushClient;
        this.pushDeviceService = pushDeviceService;
        this.imClient = imClient;
        this.redis = redis;
        this.friendMapper = friendMapper;
        this.userMapper = userMapper;
        this.groupMapper = groupMapper;
        this.groupMemberMapper = groupMemberMapper;
    }

    /**
     * @param ignoreOnline 送达回执超时的兜底推送：连接可能已经假死，路由仍显示在线，此时不再判断在线状态
     */
    public void pushPrivate(PrivateMessageVO message, boolean ignoreOnline) {
        if (!properties.isEnabled() || message == null || message.getId() == null || !isPushable(message.getType())) {
            return;
        }
        submit(() -> doPushPrivate(message, ignoreOnline));
    }

    public void pushGroup(GroupMessageVO message, Collection<Long> userIds) {
        if (!properties.isEnabled() || message == null || message.getId() == null || CollUtil.isEmpty(userIds)
                || !isPushable(message.getType())) {
            return;
        }
        List<Long> receivers = new ArrayList<>(new LinkedHashSet<>(userIds));
        submit(() -> doPushGroup(message, receivers));
    }

    private void submit(Runnable task) {
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (Exception e) {
                    log.warn("离线推送处理异常", e);
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("离线推送队列已满，丢弃本次推送");
        }
    }

    private void doPushPrivate(PrivateMessageVO message, boolean ignoreOnline) {
        if (com.bx.implatform.enums.MessageStatus.RECALL.code().equals(message.getStatus())
                || Boolean.TRUE.equals(redis.hasKey(PrivateDeliveryCompensationService.recalledKey(message.getId())))) {
            return;
        }
        Long recvId = message.getRecvId();
        if (!ignoreOnline && Boolean.TRUE.equals(imClient.isOnline(recvId))) {
            return;
        }
        // 同一条消息可能因 NOT_ONLINE 回调和回执超时兜底各触发一次
        if (!setIfAbsent(StrUtil.join(":", RedisKey.IM_PUSH_DEDUP, "p", message.getId()), DEDUP_HOURS * 3600)) {
            return;
        }
        LambdaQueryWrapper<Friend> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Friend::getUserId, recvId);
        wrapper.eq(Friend::getFriendId, message.getSendId());
        wrapper.last("limit 1");
        Friend friend = friendMapper.selectOne(wrapper);
        if (friend != null && Boolean.TRUE.equals(friend.getIsDnd())) {
            return;
        }
        if (!throttle(recvId, "p" + message.getSendId())) {
            return;
        }
        List<String> cids = pushDeviceService.findCids(List.of(recvId));
        if (cids.isEmpty()) {
            return;
        }
        String title = friend != null ? friend.getFriendNickName() : null;
        if (StrUtil.isBlank(title)) {
            User sender = userMapper.selectById(message.getSendId());
            title = sender == null ? "新消息" : sender.getNickName();
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("chatType", "PRIVATE");
        payload.put("targetId", message.getSendId());
        payload.put("messageId", message.getId());
        boolean ok = pushClient.push(cids, title, preview(message.getType(), message.getContent()), payload,
                requestId("p", message.getId(), recvId));
        log.info("私聊离线推送,消息id:{},接收者:{},设备数:{},结果:{}", message.getId(), recvId, cids.size(), ok);
    }

    private void doPushGroup(GroupMessageVO message, List<Long> userIds) {
        Set<Long> receivers = new LinkedHashSet<>(userIds);
        receivers.remove(message.getSendId());
        receivers.removeAll(imClient.getOnlineUser(new ArrayList<>(receivers)));
        if (receivers.isEmpty()) {
            return;
        }
        List<Long> atUserIds = message.getAtUserIds() == null ? List.of() : message.getAtUserIds();
        boolean atAll = atUserIds.contains(AT_ALL);
        // 免打扰的成员不推送，但被 @ 的人仍然提醒
        LambdaQueryWrapper<GroupMember> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMember::getGroupId, message.getGroupId());
        wrapper.in(GroupMember::getUserId, receivers);
        wrapper.and(w -> w.eq(GroupMember::getIsDnd, true).or().eq(GroupMember::getQuit, true));
        wrapper.select(GroupMember::getUserId, GroupMember::getIsDnd, GroupMember::getQuit);
        for (GroupMember member : groupMemberMapper.selectList(wrapper)) {
            boolean mentioned = atAll || atUserIds.contains(member.getUserId());
            if (Boolean.TRUE.equals(member.getQuit()) || !mentioned) {
                receivers.remove(member.getUserId());
            }
        }
        String conversation = "g" + message.getGroupId();
        List<Long> atReceivers = new ArrayList<>();
        List<Long> normalReceivers = new ArrayList<>();
        for (Long userId : receivers) {
            if (!throttle(userId, conversation)) {
                continue;
            }
            if (atAll || atUserIds.contains(userId)) {
                atReceivers.add(userId);
            } else {
                normalReceivers.add(userId);
            }
        }
        Group group = groupMapper.selectById(message.getGroupId());
        String title = group == null ? "群聊消息" : group.getName();
        String body = StrUtil.blankToDefault(message.getSendNickName(), "群成员") + ": "
                + preview(message.getType(), message.getContent());
        Map<String, Object> payload = new HashMap<>();
        payload.put("chatType", "GROUP");
        payload.put("targetId", message.getGroupId());
        payload.put("messageId", message.getId());
        pushGroupBatch(atReceivers, title, "[有人@我] " + body, payload, message.getId(), "ga");
        pushGroupBatch(normalReceivers, title, body, payload, message.getId(), "g");
    }

    private void pushGroupBatch(List<Long> userIds, String title, String content, Map<String, Object> payload,
                                Long messageId, String prefix) {
        if (userIds.isEmpty()) {
            return;
        }
        List<String> cids = pushDeviceService.findCids(userIds);
        List<List<String>> chunks = CollUtil.split(cids, UniPushClient.MAX_CIDS_PER_REQUEST);
        for (int i = 0; i < chunks.size(); i++) {
            boolean ok = pushClient.push(chunks.get(i), title, content, payload, requestId(prefix, messageId, i));
            log.info("群聊离线推送,消息id:{},设备数:{},结果:{}", messageId, chunks.get(i).size(), ok);
        }
    }

    /**
     * 同一用户同一会话 throttleSeconds 内只推一次
     */
    private boolean throttle(Long userId, String conversation) {
        if (properties.getThrottleSeconds() <= 0) {
            return true;
        }
        return setIfAbsent(StrUtil.join(":", RedisKey.IM_PUSH_THROTTLE, userId, conversation),
                properties.getThrottleSeconds());
    }

    private boolean setIfAbsent(String key, long seconds) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, "1", seconds, TimeUnit.SECONDS));
    }

    /**
     * uni-push 的 request_id 要求 10~32 位，重复的 request_id 会被直接丢弃，正好用作推送侧幂等
     */
    private String requestId(String prefix, Long messageId, Object suffix) {
        String id = prefix + messageId + "x" + suffix;
        if (id.length() < 10) {
            id = StrUtil.padAfter(id, 10, '0');
        }
        return id.length() > 32 ? id.substring(0, 32) : id;
    }

    private boolean isPushable(Integer type) {
        return Objects.equals(type, MessageType.TEXT.code()) || PREVIEW_LABELS.containsKey(type);
    }

    private String preview(Integer type, String content) {
        if (!properties.isShowContent()) {
            return "您收到一条新消息";
        }
        if (Objects.equals(type, MessageType.TEXT.code())) {
            return StrUtil.maxLength(StrUtil.nullToEmpty(content), TEXT_PREVIEW_LENGTH);
        }
        return PREVIEW_LABELS.getOrDefault(type, "[新消息]");
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("离线推送线程未在超时时间内结束,剩余任务:{}", executor.getQueue().size());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
