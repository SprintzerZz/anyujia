package com.bx.imserver.netty;

import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMEventType;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMUserEvent;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.processor.AbstractMessageProcessor;
import com.bx.imserver.netty.processor.ProcessorFactory;
import com.bx.imserver.netty.push.ChannelFlushCoalescer;
import com.bx.imserver.netty.push.PushFailureLogAggregator;
import com.bx.imserver.netty.push.SlowChannelBackpressureManager;
import com.bx.imserver.util.SpringContextHolder;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.timeout.IdleState;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import lombok.extern.slf4j.Slf4j;

import java.util.Objects;

/**
 * WebSocket 长连接下 文本帧的处理器 实现浏览器发送文本回写 浏览器连接状态监控
 */
@Slf4j
@ChannelHandler.Sharable
public class IMChannelHandler extends SimpleChannelInboundHandler<IMSendInfo> {

    private static final AttributeKey<Long> USER_ID_ATTR = AttributeKey.valueOf(ChannelAttrKey.USER_ID);
    private static final AttributeKey<Integer> TERMINAL_ATTR = AttributeKey.valueOf(ChannelAttrKey.TERMINAL_TYPE);

    /**
     * 读取到消息后进行处理
     *
     * @param ctx      channel上下文
     * @param sendInfo 发送消息
     */
    @Override
    protected void channelRead0(ChannelHandlerContext ctx, IMSendInfo sendInfo) {
        // 创建处理器进行处理
        AbstractMessageProcessor processor = ProcessorFactory.createProcessor(IMCmdType.fromCode(sendInfo.getCmd()));
        if (processor == null) {
            // 旧服务端收到新指令或客户端发了未知指令，忽略即可，不能让连接因 NPE 进入异常状态
            log.warn("未知指令,cmd:{},{}", sendInfo.getCmd(), ctx.channel().id().asShortText());
            return;
        }
        processor.process(ctx, processor.transForm(sendInfo.getData()));
    }

    /**
     * 出现异常的处理 打印报错日志
     *
     * @param ctx   channel上下文
     * @param cause 异常信息
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (PushFailureLogAggregator.isClosedChannelLike(cause)) {
            log.debug("通道断连异常,{},{}", ctx.channel().id().asShortText(), cause.getMessage());
            return;
        }
        log.error("通道异常,{},{}", ctx.channel().id().asShortText(), cause.getMessage());
        //关闭上下文
        //ctx.close();
    }

    /**
     * 监控浏览器上线
     *
     * @param ctx channel上下文
     */
    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        IMChannelGroup.add(ctx.channel());
        log.debug("{}连接", ctx.channel().id().asLongText());
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        SlowChannelBackpressureManager manager = SpringContextHolder.getBeanOrNull(SlowChannelBackpressureManager.class);
        if (manager != null) {
            manager.onWritabilityChanged(ctx.channel());
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) {
        ChannelFlushCoalescer.clearPendingState(ctx.channel());
        SlowChannelBackpressureManager manager = SpringContextHolder.getBeanOrNull(SlowChannelBackpressureManager.class);
        if (manager != null) {
            manager.onChannelRemoved(ctx.channel());
        }
        Long userId = ctx.channel().attr(USER_ID_ATTR).get();
        Integer terminal = ctx.channel().attr(TERMINAL_ATTR).get();
        if (Objects.isNull(userId) || Objects.isNull(terminal)) {
            return;
        }
        // P4-FIX3-02(P1-03)：先按 ChannelHandlerContext 实例条件移除本地映射，
        // 避免同网关重连后旧断连移除新连接或误发 OFFLINE 事件
        if (!UserChannelCtxMap.removeChannelCtx(userId, terminal, ctx)) {
            log.debug("本地通道已被更新连接替换，跳过断连清理, userId:{}, terminal:{}, {}",
                    userId, terminal, ctx.channel().id().asShortText());
            return;
        }
        String connGen = ctx.channel().attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
        RedisMQTemplate redisTemplate = SpringContextHolder.getBean(RedisMQTemplate.class);
        org.springframework.data.redis.core.StringRedisTemplate srt =
                SpringContextHolder.getBeanOrNull(org.springframework.data.redis.core.StringRedisTemplate.class);
        boolean cleaned = ConnectionRoutingScript.atomicDisconnectCleanup(
                srt, redisTemplate, userId, terminal, IMServerGroup.serverId, connGen);
        if (cleaned) {
            // 仅当原子脚本核实当前网关与完整代次匹配并成功删除双键后，才推送下线事件
            IMUserEvent event = new IMUserEvent();
            event.setEventType(IMEventType.OFFLINE.code());
            event.setUserInfo(new IMUserInfo(userId, terminal));
            SpringContextHolder.getBean(MQPublisher.class)
                    .sendAsync(IMRedisKey.IM_USER_EVENT_QUEUE, userId.toString(), event);
            log.info("断开连接,userId:{},终端类型:{},{}", userId, terminal, ctx.channel().id().asLongText());
        } else {
            log.debug("远端连接路由/代次已变更，旧断连不清理且不发送下线事件, userId:{}, terminal:{}, connGen:{}",
                    userId, terminal, connGen);
        }
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            IdleState state = ((IdleStateEvent)evt).state();
            if (state == IdleState.READER_IDLE) {
                // 在规定时间内没有收到客户端的上行数据, 主动断开连接
                Long userId = ctx.channel().attr(USER_ID_ATTR).get();
                Integer terminal = ctx.channel().attr(TERMINAL_ATTR).get();
                log.info("心跳超时，即将断开连接,用户id:{},终端类型:{} ", userId, terminal);
                ChannelFlushCoalescer.flushBeforeClose(ctx.channel());
                ctx.channel().close();
            }
        } else {
            super.userEventTriggered(ctx, evt);
        }

    }
}