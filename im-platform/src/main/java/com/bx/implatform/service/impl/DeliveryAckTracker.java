package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 私聊消息送达回执跟踪。
 * 服务端写入 channel 成功后登记一条"等待回执"，超时仍是未送达状态就按终端补推；补推次数用完后
 * 视为连接假死，对 App 终端走离线推送兜底。是否已回执以消息状态为准，所以回执本身不需要清理登记
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeliveryAckTracker {

    private static final int SCAN_BATCH = 200;
    private static final long RETRY_COUNTER_HOURS = 1;

    private final DeliveryAckProperties properties;
    private final StringRedisTemplate redis;
    private final PrivateMessageBatchStore batchStore;
    private final PrivateMessageMapper privateMessageMapper;
    private final OfflinePushService offlinePushService;
    // IMClient -> 消息监听器 -> DeliveryAckTracker 构成循环依赖，需延迟注入
    @Lazy
    @Autowired
    private IMClient imClient;

    public void track(Long messageId, Long userId, Integer terminal) {
        if (!properties.isEnabled()) {
            return;
        }
        String retryKey = StrUtil.join(":", RedisKey.IM_DELIVERY_ACK_RETRY, messageId, terminal);
        Long attempt = redis.opsForValue().increment(retryKey);
        redis.expire(retryKey, RETRY_COUNTER_HOURS, TimeUnit.HOURS);
        String member = StrUtil.join(":", messageId, userId, terminal, attempt);
        long deadline = System.currentTimeMillis() + properties.getTimeoutSeconds() * 1000L;
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT, member, deadline);
    }

    @Scheduled(fixedDelay = 2000)
    public void scan() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            Set<String> due = redis.opsForZSet().rangeByScore(RedisKey.IM_DELIVERY_ACK_WAIT, 0,
                    System.currentTimeMillis(), 0, SCAN_BATCH);
            if (due == null) {
                return;
            }
            for (String member : due) {
                // 多实例同时扫描时，只有删除成功的实例处理这条登记
                Long removed = redis.opsForZSet().remove(RedisKey.IM_DELIVERY_ACK_WAIT, member);
                if (removed != null && removed > 0) {
                    handleTimeout(member);
                }
            }
        } catch (Exception e) {
            log.error("送达回执超时扫描异常", e);
        }
    }

    private void handleTimeout(String member) {
        String[] parts = member.split(":");
        if (parts.length != 4) {
            return;
        }
        Long messageId = Long.valueOf(parts[0]);
        Long userId = Long.valueOf(parts[1]);
        Integer terminal = Integer.valueOf(parts[2]);
        long attempt = Long.parseLong(parts[3]);
        PrivateMessage message = batchStore.findPending(messageId);
        if (message == null) {
            message = privateMessageMapper.selectById(messageId);
        }
        if (message == null || !Objects.equals(message.getRecvId(), userId)
                || !MessageStatus.PENDING.code().equals(message.getStatus())) {
            return;
        }
        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        if (attempt > properties.getMaxRetries()) {
            log.info("送达回执超时且补推次数用尽,消息id:{},接收者:{},终端:{}", messageId, userId, terminal);
            if (IMTerminalType.APP.code().equals(terminal)) {
                offlinePushService.pushPrivate(vo, true);
            }
            return;
        }
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(message.getSendId(), IMTerminalType.UNKNOW.code()));
        sendMessage.setRecvId(userId);
        sendMessage.setRecvTerminals(List.of(terminal));
        sendMessage.setSendToSelf(false);
        sendMessage.setSendResult(true);
        sendMessage.setData(vo);
        imClient.sendPrivateMessage(sendMessage);
        log.info("送达回执超时补推,消息id:{},接收者:{},终端:{},第{}次", messageId, userId, terminal, attempt);
    }
}
