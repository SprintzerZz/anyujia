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
            if (IMSendCode.SUCCESS.code().equals(code)) {
                if (ackProperties.isEnabled()) {
                    // 写入 channel 成功不代表客户端收到，等客户端回执再标记送达
                    ackTracker.track(messageInfo.getId(), messageInfo.getRecvId(), terminal);
                } else {
                    messageIds.add(messageInfo.getId());
                }
                log.debug("消息推送成功，消息id:{}，发送者:{},接收者:{},终端:{}", messageInfo.getId(),
                    result.getSender().getId(), result.getReceiver().getId(), terminal);
            } else if ((IMSendCode.NOT_ONLINE.code().equals(code) || IMSendCode.NOT_FIND_CHANNEL.code().equals(code))
                && IMTerminalType.APP.code().equals(terminal)) {
                offlineMessages.putIfAbsent(messageInfo.getId(), messageInfo);
            }
        }
        // 批量修改状态，消息可能仍在 Redis 暂存区尚未入库
        if (CollUtil.isNotEmpty(messageIds)) {
            batchStore.markDelivered(messageIds);
        }
        offlineMessages.values().forEach(m -> offlinePushService.pushPrivate(m, false));
    }
}
