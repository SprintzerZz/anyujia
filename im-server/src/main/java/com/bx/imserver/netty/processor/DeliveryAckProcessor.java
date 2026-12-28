package com.bx.imserver.netty.processor;

import cn.hutool.core.collection.CollUtil;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imserver.constant.ChannelAttrKey;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 客户端送达回执，上行数据格式: {"cmd":7,"data":{"ids":[1,2,3]}}
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeliveryAckProcessor extends AbstractMessageProcessor<List<Long>> {

    /**
     * 单次回执最多携带的消息数，超出部分丢弃，防止异常客户端放大下游写入
     */
    private static final int MAX_IDS_PER_ACK = 200;

    private final MQPublisher mqPublisher;

    @Override
    public void process(ChannelHandlerContext ctx, List<Long> ids) {
        Long userId = ctx.channel().attr(AttributeKey.<Long>valueOf(ChannelAttrKey.USER_ID)).get();
        Integer terminal = ctx.channel().attr(AttributeKey.<Integer>valueOf(ChannelAttrKey.TERMINAL_TYPE)).get();
        String connGen = ctx.channel().attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
        String devId = ctx.channel().attr(AttributeKey.<String>valueOf(ChannelAttrKey.DEVICE_ID)).get();
        if (Objects.isNull(userId) || Objects.isNull(terminal) || CollUtil.isEmpty(ids)) {
            return;
        }
        IMDeliveryAck ack = new IMDeliveryAck();
        ack.setUserId(userId);
        ack.setTerminal(terminal);
        ack.setIds(ids);
        ack.setConnGen(connGen);
        ack.setDeviceId(devId);
        mqPublisher.sendAsync(IMRedisKey.IM_MESSAGE_DELIVERY_ACK_QUEUE, userId.toString(), ack);
        log.debug("送达回执,userId:{},终端:{},数量:{}", userId, terminal, ids.size());
    }

    @Override
    public List<Long> transForm(Object o) {
        if (!(o instanceof Map<?, ?> map) || !(map.get("ids") instanceof Collection<?> raw)) {
            return List.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (Object id : raw) {
            if (ids.size() >= MAX_IDS_PER_ACK) {
                break;
            }
            try {
                if (id != null) {
                    ids.add(Long.valueOf(id.toString()));
                }
            } catch (NumberFormatException ignored) {
                // 非法 id 直接忽略
            }
        }
        return new ArrayList<>(ids);
    }
}
