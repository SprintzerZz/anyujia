package com.bx.imclient.task;

import com.bx.imclient.listener.EventListenerMulticaster;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.model.IMUserEvent;
import com.bx.imcommon.mq.MQConsumer;
import com.bx.imcommon.mq.MQListener;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
@MQListener(queue = IMRedisKey.IM_USER_EVENT_QUEUE)
public class UserEventTask extends MQConsumer<IMUserEvent> {

    private final EventListenerMulticaster listenerMulticaster;
    @Override
    public void onMessage(List<IMUserEvent> events) {
        listenerMulticaster.multicast(events);
    }
}
