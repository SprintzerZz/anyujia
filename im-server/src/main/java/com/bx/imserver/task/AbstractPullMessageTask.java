package com.bx.imserver.task;

import com.bx.imcommon.mq.MQConsumer;
import com.bx.imserver.netty.IMServerGroup;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

@Slf4j
public abstract class AbstractPullMessageTask<T> extends MQConsumer<T> {

    @Autowired
    private IMServerGroup serverGroup;

    @Override
    public String queueName() {
        return String.join(":",  super.queueName(), IMServerGroup.serverId + "");
    }

    @Override
    public boolean isReady() {
        return serverGroup.isReady();
    }
}
