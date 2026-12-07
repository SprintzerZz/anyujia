package com.bx.imserver.netty.processor;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imserver.util.SpringContextHolder;

public class ProcessorFactory {

    public static AbstractMessageProcessor createProcessor(IMCmdType cmd) {
        if (cmd == null) {
            return null;
        }
        return switch (cmd) {
            case FORCE_LOGOUT -> SpringContextHolder.getApplicationContext().getBean(ForceLogoutProcessor.class);
            case LOGIN->SpringContextHolder.getApplicationContext().getBean(LoginProcessor.class);
            case HEART_BEAT -> SpringContextHolder.getApplicationContext().getBean(HeartbeatProcessor.class);
            case PRIVATE_MESSAGE->SpringContextHolder.getApplicationContext().getBean(PrivateMessageProcessor.class);
            case GROUP_MESSAGE->SpringContextHolder.getApplicationContext().getBean(GroupMessageProcessor.class);
            case SYSTEM_MESSAGE->SpringContextHolder.getApplicationContext().getBean(SystemMessageProcessor.class);
            case DELIVERY_ACK -> SpringContextHolder.getApplicationContext().getBean(DeliveryAckProcessor.class);
            default -> null;
        };
    }

}
