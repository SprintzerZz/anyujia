package com.bx.implatform.listener;

import com.bx.imclient.annotation.IMListener;
import com.bx.imclient.listener.MessageListener;
import com.bx.imcommon.enums.IMListenerType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMSendResult;
import com.bx.implatform.service.impl.OfflinePushService;
import com.bx.implatform.vo.GroupMessageVO;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Slf4j
@IMListener(type = IMListenerType.GROUP_MESSAGE)
@AllArgsConstructor
public class GroupMessageListener implements MessageListener<GroupMessageVO> {

    private final OfflinePushService offlinePushService;

    @Override
    public void process(List<IMSendResult<GroupMessageVO>> results) {
        Map<Long, GroupMessageVO> messages = new LinkedHashMap<>();
        Map<Long, Set<Long>> offlineReceivers = new LinkedHashMap<>();
        for (IMSendResult<GroupMessageVO> result : results) {
            GroupMessageVO messageInfo = result.getData();
            if (Objects.isNull(messageInfo)) {
                continue;
            }
            Integer code = result.getCode();
            if (IMSendCode.SUCCESS.code().equals(code)) {
                log.debug("消息送达，消息id:{}，发送者:{},接收者:{},终端:{}", messageInfo.getId(), result.getSender().getId(),
                    result.getReceiver().getId(), result.getReceiver().getTerminal());
            } else if (messageInfo.getId() != null
                && (IMSendCode.NOT_ONLINE.code().equals(code) || IMSendCode.NOT_FIND_CHANNEL.code().equals(code))
                && IMTerminalType.APP.code().equals(result.getReceiver().getTerminal())) {
                messages.putIfAbsent(messageInfo.getId(), messageInfo);
                offlineReceivers.computeIfAbsent(messageInfo.getId(), k -> new LinkedHashSet<>())
                    .add(result.getReceiver().getId());
            }
        }
        offlineReceivers.forEach((id, userIds) -> offlinePushService.pushGroup(messages.get(id), userIds));
    }

}
