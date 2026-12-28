package com.bx.implatform.util;

import com.alibaba.fastjson.JSON;
import com.bx.imclient.IMClient;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.RouteKeyUtil;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.vo.AppointmentCardVO;
import com.bx.implatform.vo.ContractCardVO;
import com.bx.implatform.vo.HouseCardVO;
import com.bx.implatform.vo.PrivateMessageVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Date;

/**
 * 以用户身份发送业务卡片类私聊消息(房源卡片、预约卡片、合同卡片),这些类型不允许客户端直接发送
 */
@Component
@RequiredArgsConstructor
public class RentMessageSender {

    private final PrivateMessageService privateMessageService;
    private final IMClient imClient;

    /**
     * @param sendId         发送者id
     * @param senderTerminal 发送者当前终端。传入真实终端时,该终端不会收到推送,需要由调用方用返回值自行插入;
     *                       传入null时,发送者的所有终端都会收到推送
     * @param recvId         接收者id
     * @param type           消息类型
     * @param content        消息内容,序列化为json
     * @return 已保存的消息
     */
    public PrivateMessageVO send(Long sendId, Integer senderTerminal, Long recvId, MessageType type, Object content) {
        PrivateMessage message = new PrivateMessage();
        message.setSendId(sendId);
        message.setRecvId(recvId);
        message.setConvKey(ConvUtil.buildConvKey(sendId, recvId));
        message.setContent(JSON.toJSONString(content));
        message.setType(type.code());
        message.setStatus(MessageStatus.PENDING.code());
        message.setSendTime(new Date());
        message.setRefHouseId(extractRefHouseId(content));
        privateMessageService.saveMessage(message);
        PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
        Integer terminal = senderTerminal == null ? IMTerminalType.UNKNOW.code() : senderTerminal;
        IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
        sendMessage.setSender(new IMUserInfo(sendId, terminal));
        sendMessage.setRecvId(recvId);
        sendMessage.setSendToSelf(true);
        sendMessage.setSendResult(true);
        sendMessage.setRouteKey(RouteKeyUtil.privateRouteKey(sendId, recvId));
        sendMessage.setData(vo);
        imClient.sendPrivateMessage(sendMessage);
        return vo;
    }

    private static Long extractRefHouseId(Object content) {
        if (content instanceof HouseCardVO card) {
            return card.getHouseId();
        }
        if (content instanceof AppointmentCardVO card) {
            return card.getHouseId();
        }
        if (content instanceof ContractCardVO card) {
            return card.getHouseId();
        }
        return null;
    }
}
