package com.bx.imserver.netty.processor;

import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.model.IMHeartbeatInfo;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.EncodedSendInfo;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class HeartbeatProcessor extends AbstractMessageProcessor<IMHeartbeatInfo> {

    private static final IMHeartbeatInfo EMPTY_HEARTBEAT = new IMHeartbeatInfo();
    private static final AttributeKey<Long> HEARTBEAT_TIMES_ATTR = AttributeKey.valueOf(ChannelAttrKey.HEARTBEAT_TIMES);
    private static final AttributeKey<Long> USER_ID_ATTR = AttributeKey.valueOf(ChannelAttrKey.USER_ID);
    private static final AttributeKey<Integer> TERMINAL_ATTR = AttributeKey.valueOf(ChannelAttrKey.TERMINAL_TYPE);

    private final RedisMQTemplate redisMQTemplate;

    @Override
    public void process(ChannelHandlerContext ctx, IMHeartbeatInfo beatInfo) {
        // 复用预编码心跳应答，消除海量长连接下每秒上万次对象分配与 JSON 序列化
        ctx.channel().writeAndFlush(EncodedSendInfo.heartbeatPong());
        // 设置属性
        Long current = ctx.channel().attr(HEARTBEAT_TIMES_ATTR).get();
        long heartbeatTimes = (current == null ? 0L : current) + 1L;
        ctx.channel().attr(HEARTBEAT_TIMES_ATTR).set(heartbeatTimes);
        if (heartbeatTimes % 10 == 0) {
            // 每心跳10次，用户在线状态续一次命
            Long userId = ctx.channel().attr(USER_ID_ATTR).get();
            Integer terminal = ctx.channel().attr(TERMINAL_ATTR).get();
            if (userId != null && terminal != null) {
                String key = IMRedisKey.userServerIdKey(userId, terminal);
                redisMQTemplate.expire(key, IMConstant.ONLINE_TIMEOUT_SECOND, TimeUnit.SECONDS);
            }
        }
        if (log.isDebugEnabled()) {
            Long userId = ctx.channel().attr(USER_ID_ATTR).get();
            log.debug("心跳,userId:{},{}", userId, ctx.channel().id().asLongText());
        }
    }

    @Override
    public IMHeartbeatInfo transForm(Object o) {
        return EMPTY_HEARTBEAT;
    }
}
