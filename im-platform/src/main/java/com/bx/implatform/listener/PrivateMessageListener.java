package com.bx.implatform.listener;

import cn.hutool.core.collection.CollUtil;
import com.bx.imclient.annotation.IMListener;
import com.bx.imclient.listener.MessageListener;
import com.bx.imcommon.enums.IMListenerType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMSendResult;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.service.impl.DeliveryAckTracker;
import com.bx.implatform.service.impl.OfflinePushService;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@IMListener(type = IMListenerType.PRIVATE_MESSAGE)
public class PrivateMessageListener implements MessageListener<PrivateMessageVO> {
    @Autowired
    private PrivateMessageBatchStore batchStore;
    @Autowired
    private DeliveryAckProperties ackProperties;
    @Autowired
    private DeliveryAckTracker ackTracker;
    @Autowired
    private OfflinePushService offlinePushService;

    @Override
    public void process(List<IMSendResult<PrivateMessageVO>> results) {
        Set<Long> messageIds = new HashSet<>();
        List<DeliveryAckTracker.TrackItem> trackItems = new ArrayList<>();
        List<DeliveryAckTracker.TrackItem> offlineItems = new ArrayList<>();
        Map<Long, PrivateMessageVO> offlineMessages = new LinkedHashMap<>();
        for (IMSendResult<PrivateMessageVO> result : results) {
            PrivateMessageVO messageInfo = result.getData();
            // 只处理发给接收方的消息，同步给发送方其他终端的不算送达
            if (Objects.isNull(messageInfo) || Objects.isNull(messageInfo.getId())
                || !result.getReceiver().getId().equals(messageInfo.getRecvId())) {
                continue;
            }
            Integer code = result.getCode();
            Integer terminal = result.getReceiver().getTerminal();
            String connGen = result.getConnGen() == null ? "" : result.getConnGen();
            if (IMSendCode.SUCCESS.code().equals(code)) {
                if (ackProperties.isEnabled()) {
                    // P1-09 携带实际写入 Channel 的连接代次登记终端级待确认任务
                    trackItems.add(new DeliveryAckTracker.TrackItem(
                            messageInfo.getId(), messageInfo.getRecvId(), terminal, connGen));
                } else {
                    messageIds.add(messageInfo.getId());
                }
                log.debug("消息推送成功，消息id:{}，发送者:{},接收者:{},终端:{}", messageInfo.getId(),
                    result.getSender().getId(), result.getReceiver().getId(), terminal);
            } else if (IMSendCode.NOT_ONLINE.code().equals(code) || IMSendCode.NOT_FIND_CHANNEL.code().equals(code)) {
                // P1-10 & P1-R06/R07 目标终端离线回调须携带连接身份复核，禁止旧离线结果误删新连接等待任务；P5-OPT-03 合并批量清理
                if (ackProperties.isEnabled() && ackTracker != null) {
                    offlineItems.add(new DeliveryAckTracker.TrackItem(
                            messageInfo.getId(), messageInfo.getRecvId(), terminal, connGen));
                }
                if (IMTerminalType.APP.code().equals(terminal)) {
                    offlineMessages.putIfAbsent(messageInfo.getId(), messageInfo);
                }
            } else if (IMSendCode.UNKONW_ERROR.code().equals(code)) {
                // P4-07 / P4-10 不再静默吞掉 Netty 写失败：纳入终端级补推队列，App 同步走离线推送兜底
                if (ackProperties.isEnabled()) {
                    trackItems.add(new DeliveryAckTracker.TrackItem(
                            messageInfo.getId(), messageInfo.getRecvId(), terminal, connGen));
                }
                if (IMTerminalType.APP.code().equals(terminal)) {
                    offlineMessages.putIfAbsent(messageInfo.getId(), messageInfo);
                }
                log.warn("私聊网关写入失败，已纳入补偿/离线兜底, msgId:{}, recvId:{}, terminal:{}",
                        messageInfo.getId(), messageInfo.getRecvId(), terminal);
            }
        }
        if (CollUtil.isNotEmpty(trackItems)) {
            ackTracker.trackBatch(trackItems);
        }
        if (CollUtil.isNotEmpty(offlineItems)) {
            ackTracker.onTerminalsOfflineBatch(offlineItems);
        }
        // 批量修改状态，消息可能仍在 Redis 暂存区尚未入库
        if (CollUtil.isNotEmpty(messageIds)) {
            batchStore.markDelivered(messageIds);
        }
        offlineMessages.values().forEach(m -> offlinePushService.pushPrivate(m, false));
    }
}
