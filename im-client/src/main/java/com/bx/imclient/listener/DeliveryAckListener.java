package com.bx.imclient.listener;

import com.bx.imcommon.model.IMDeliveryAck;

import java.util.List;

/**
 * 客户端送达回执回调，由业务层实现
 */
public interface DeliveryAckListener {

    void process(List<IMDeliveryAck> acks);

}
