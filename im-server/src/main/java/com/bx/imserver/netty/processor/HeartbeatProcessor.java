package com.bx.imserver.netty.processor;

import cn.hutool.core.bean.BeanUtil;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMHeartbeatInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.ConnectionRoutingScript;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.IMServerGroup;
import com.bx.imserver.netty.push.ChannelFlushCoalescer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;

@Slf4j
@Component
@RequiredArgsConstructor
public class HeartbeatProcessor extends AbstractMessageProcessor<IMHeartbeatInfo> {

    private static final IMHeartbeatInfo EMPTY_HEARTBEAT = new IMHeartbeatInfo();
    private static final AttributeKey<Long> HEARTBEAT_TIMES_ATTR = AttributeKey.valueOf(ChannelAttrKey.HEARTBEAT_TIMES);
    private static final AttributeKey<Long> USER_ID_ATTR = AttributeKey.valueOf(ChannelAttrKey.USER_ID);
    private static final AttributeKey<Integer> TERMINAL_ATTR = AttributeKey.valueOf(ChannelAttrKey.TERMINAL_TYPE);
    private static final AttributeKey<String> CONN_GEN_ATTR = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);

    private final RedisMQTemplate redisMQTemplate;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    /** 对照实验开关（默认 true 复用预编码心跳应答；设为 false 还原每次分配+序列化） */
    @Value("${websocket.pre-encoded-heartbeat:true}")
    private boolean preEncodedHeartbeat = true;

    void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public void process(ChannelHandlerContext ctx, IMHeartbeatInfo beatInfo) {
        if (preEncodedHeartbeat) {
            // 复用预编码心跳应答，消除海量长连接下每秒上万次对象分配与 JSON 序列化；心跳立即 Flush 并清理合并挂起计数
            ChannelFlushCoalescer.clearPendingState(ctx.channel());
            ctx.channel().writeAndFlush(EncodedSendInfo.heartbeatPong());
        } else {
            IMSendInfo<Object> sendInfo = new IMSendInfo<>();
            sendInfo.setCmd(IMCmdType.HEART_BEAT.code());
            ChannelFlushCoalescer.clearPendingState(ctx.channel());
            ctx.channel().writeAndFlush(sendInfo);
        }
        // 设置属性
        Long current = ctx.channel().attr(HEARTBEAT_TIMES_ATTR).get();
        long heartbeatTimes = (current == null ? 0L : current) + 1L;
        ctx.channel().attr(HEARTBEAT_TIMES_ATTR).set(heartbeatTimes);
        if (heartbeatTimes % 10 == 0) {
            // P4-FIX3-02(P1-03)：每心跳10次在单次 Lua 内核实网关与完整连接代次后同时续期两键相同 TTL
            Long userId = ctx.channel().attr(USER_ID_ATTR).get();
            Integer terminal = ctx.channel().attr(TERMINAL_ATTR).get();
            String connGen = ctx.channel().attr(CONN_GEN_ATTR).get();
            if (userId != null && terminal != null) {
                ConnectionRoutingScript.atomicHeartbeatRenew(
                        stringRedisTemplate,
                        redisMQTemplate,
                        userId,
                        terminal,
                        IMServerGroup.serverId,
                        connGen,
                        IMConstant.ONLINE_TIMEOUT_SECOND
                );
            }
        }
        if (log.isDebugEnabled()) {
            Long userId = ctx.channel().attr(USER_ID_ATTR).get();
            log.debug("心跳,userId:{},{}", userId, ctx.channel().id().asLongText());
        }
    }

    @Override
    public IMHeartbeatInfo transForm(Object o) {
        if (preEncodedHeartbeat) {
            return EMPTY_HEARTBEAT;
        }
        if (o instanceof Map<?, ?> map) {
            return BeanUtil.fillBeanWithMap(map, new IMHeartbeatInfo(), false);
        }
        return new IMHeartbeatInfo();
    }
}
