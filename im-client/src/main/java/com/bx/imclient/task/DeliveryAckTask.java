package com.bx.imclient.task;

import cn.hutool.core.collection.CollUtil;
import com.bx.imclient.listener.DeliveryAckListener;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.imcommon.mq.MQConsumer;
import com.bx.imcommon.mq.MQListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;

@Component
@MQListener(queue = IMRedisKey.IM_MESSAGE_DELIVERY_ACK_QUEUE)
public class DeliveryAckTask extends MQConsumer<IMDeliveryAck> {

    @Autowired(required = false)
    private List<DeliveryAckListener> listeners = Collections.emptyList();

    @Override
    public void onMessage(List<IMDeliveryAck> acks) {
        if (CollUtil.isEmpty(acks)) {
            return;
        }
        listeners.forEach(listener -> listener.process(acks));
    }
}
