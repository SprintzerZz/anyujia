package com.bx.imserver.netty.push;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.lifecycle.GracefulShutdown;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.IMServerGroup;
import com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-08 Netty 写水位背压、慢连接分级隔离与网关动态过载状态机单元测试。
 */
class BackpressureAndOverloadTest {

    private ServerPrometheusMetrics newMetrics() {
        GracefulShutdown gs = mock(GracefulShutdown.class);
        when(gs.isDraining()).thenReturn(false);
        ServerPrometheusMetrics m = new ServerPrometheusMetrics(gs);
        m.init();
        return m;
    }

    private EncodedSendInfo frame(Object data) {
        com.bx.imcommon.model.IMSendInfo<Object> info = new com.bx.imcommon.model.IMSendInfo<>();
        info.setCmd(IMCmdType.GROUP_MESSAGE.code());
        info.setData(data);
        return EncodedSendInfo.of(info);
    }

    private EmbeddedChannel unwritableChannel() {
        EmbeddedChannel ch = new EmbeddedChannel(new MessageProtocolEncoder());
        // 低/高水位设为极小值，写入一帧不 flush 即触发 channel.isWritable() == false
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(16, 32));
        ch.write(frame(Map.of("groupId", 301L, "seqNo", 1L, "pad", "0123456789abcdefghijklmnopqrstuvwxyz0123456789")));
        assertFalse(ch.isWritable());
        return ch;
    }

    @Test
    void slowChannelBuffersBrieflyThenDrainsInFifoOrderWhenWritable() {
        GroupPushProperties props = new GroupPushProperties();
        props.setBackpressureEnabled(true);
        props.setMaxChannelBufferFrames(8);
        props.setSlowDegradeAfterMs(1000L);
        props.setSlowCloseAfterMs(10_000L);

        AtomicLong now = new AtomicLong(1000L);
        ServerPrometheusMetrics metrics = newMetrics();
        SlowChannelBackpressureManager manager = new SlowChannelBackpressureManager(
                props, new ChannelFlushCoalescer(props, metrics), new PushFailureLogAggregator(props, metrics), metrics, now::get);

        EmbeddedChannel ch = unwritableChannel();
        try {
            IMUserInfo user = new IMUserInfo(101L, 0);
            AtomicInteger ok = new AtomicInteger();
            GroupPushDispatcher.PushCallback cb = new GroupPushDispatcher.PushCallback() {
                @Override
                public void onWriteSuccess(IMUserInfo receiver) {
                    ok.incrementAndGet();
                }

                @Override
                public void onNotFindChannel(IMUserInfo receiver) {
                }

                @Override
                public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
                }
            };

            // 短暂不可写进入有界缓冲
            var d1 = manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 2L)), 128,
                    user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 2L), cb);
            var d2 = manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 3L)), 128,
                    user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 3L), cb);
            assertEquals(SlowChannelBackpressureManager.WriteDecision.BUFFERED, d1);
            assertEquals(SlowChannelBackpressureManager.WriteDecision.BUFFERED, d2);
            assertEquals(256L, manager.getGlobalBufferedBytes());
            assertEquals(1, manager.getUnwritableChannelCount());

            // 刷出前置阻塞帧使通道恢复可写
            ch.flush();
            assertTrue(ch.isWritable());
            manager.onWritabilityChanged(ch);

            assertEquals(0L, manager.getGlobalBufferedBytes());
            assertEquals(0, manager.getUnwritableChannelCount());
            assertEquals(2, ok.get());

            // 按严格 FIFO 顺序读出 seqNo 1, 2, 3
            TextWebSocketFrame f1 = ch.readOutbound();
            TextWebSocketFrame f2 = ch.readOutbound();
            TextWebSocketFrame f3 = ch.readOutbound();
            assertTrue(f1.text().contains("\"seqNo\":1"));
            assertTrue(f2.text().contains("\"seqNo\":2"));
            assertTrue(f3.text().contains("\"seqNo\":3"));
            f1.release();
            f2.release();
            f3.release();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void sustainedSlowChannelDegradesRecoverableMessagesAndSendsSyncHintOnRecovery() {
        GroupPushProperties props = new GroupPushProperties();
        props.setBackpressureEnabled(true);
        props.setSlowDegradeAfterMs(1000L);
        props.setSlowCloseAfterMs(10_000L);
        props.setAllowDegradeToSync(true);

        AtomicLong now = new AtomicLong(1000L);
        ServerPrometheusMetrics metrics = newMetrics();
        SlowChannelBackpressureManager manager = new SlowChannelBackpressureManager(
                props, new ChannelFlushCoalescer(props, metrics), new PushFailureLogAggregator(props, metrics), metrics, now::get);

        EmbeddedChannel ch = unwritableChannel();
        try {
            IMUserInfo user = new IMUserInfo(102L, 0);
            GroupPushDispatcher.PushCallback noopCb = new GroupPushDispatcher.PushCallback() {
                @Override
                public void onWriteSuccess(IMUserInfo receiver) {
                }

                @Override
                public void onNotFindChannel(IMUserInfo receiver) {
                }

                @Override
                public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
                }
            };

            // t=1000ms：首次不可写，先进入缓冲
            assertEquals(SlowChannelBackpressureManager.WriteDecision.BUFFERED,
                    manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 10L)), 128,
                            user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 10L), noopCb));

            // t=2200ms：持续不可写 > 1000ms，可恢复群消息降级为补拉，并把原缓冲一并折算释放
            now.set(2200L);
            assertEquals(SlowChannelBackpressureManager.WriteDecision.DEGRADED_TO_SYNC,
                    manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 12L)), 128,
                            user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 12L), noopCb));
            assertEquals(0L, manager.getGlobalBufferedBytes());

            // 不可补拉消息（recoverable=null）绝不静默降级
            assertEquals(SlowChannelBackpressureManager.WriteDecision.REJECTED_OR_CLOSED,
                    manager.handleOutbound(ch, frame("control-like"), 128, user, 1L, null, noopCb));

            // 通道恢复可写 -> 主动推送 cmd=8 SYNC_HINT 告知客户端核对 groupId=301 最高尾序号 12
            ch.flush();
            TextWebSocketFrame first = ch.readOutbound();
            first.release();
            manager.onWritabilityChanged(ch);

            TextWebSocketFrame hint = ch.readOutbound();
            assertNotNull(hint);
            assertTrue(hint.text().contains("\"cmd\":8"));
            assertTrue(hint.text().contains("\"301\":12"));
            hint.release();

            String scrape = metrics.scrape();
            assertTrue(scrape.contains("im_server_backpressure_degraded_total 2.0"));
            assertTrue(scrape.contains("im_server_backpressure_sync_hints_total 1.0"));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void abnormalSlowChannelBeyondCloseThresholdIsClosedAndReleasesAllMemory() {
        GroupPushProperties props = new GroupPushProperties();
        props.setBackpressureEnabled(true);
        props.setSlowCloseAfterMs(10_000L);

        AtomicLong now = new AtomicLong(1000L);
        ServerPrometheusMetrics metrics = newMetrics();
        SlowChannelBackpressureManager manager = new SlowChannelBackpressureManager(
                props, new ChannelFlushCoalescer(props, metrics), new PushFailureLogAggregator(props, metrics), metrics, now::get);

        EmbeddedChannel ch = unwritableChannel();
        IMUserInfo user = new IMUserInfo(103L, 0);
        AtomicInteger failed = new AtomicInteger();
        GroupPushDispatcher.PushCallback cb = new GroupPushDispatcher.PushCallback() {
            @Override
            public void onWriteSuccess(IMUserInfo receiver) {
            }

            @Override
            public void onNotFindChannel(IMUserInfo receiver) {
            }

            @Override
            public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
                failed.incrementAndGet();
            }
        };

        manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 20L)), 256,
                user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 20L), cb);
        assertEquals(256L, manager.getGlobalBufferedBytes());

        // 持续不可写达到 10s：强制关闭慢连接，释放全局内存与不可写计数
        now.set(11_500L);
        var decision = manager.handleOutbound(ch, frame(Map.of("groupId", 301L, "seqNo", 21L)), 256,
                user, 1L, new SlowChannelBackpressureManager.RecoverableIdentity(301L, 21L), cb);
        assertEquals(SlowChannelBackpressureManager.WriteDecision.REJECTED_OR_CLOSED, decision);
        assertFalse(ch.isActive());
        assertEquals(0L, manager.getGlobalBufferedBytes());
        assertEquals(0, manager.getUnwritableChannelCount());
        assertEquals(1, failed.get());
        assertTrue(metrics.scrape().contains("im_server_backpressure_closed_total 1.0"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void gatewayOverloadStateMachineTransitionsDebouncesRecoversAndPublishesToRedis() {
        GroupPushProperties props = new GroupPushProperties();
        props.setOverloadTriggerWindows(3);
        props.setOverloadRecoverCooldownWindows(3);

        ServerPrometheusMetrics metrics = newMetrics();
        RedisMQTemplate redis = mock(RedisMQTemplate.class);
        ValueOperations<String, Object> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        IMServerGroup.serverId = 7L;

        GatewayOverloadController controller = new GatewayOverloadController(props, null, null, redis, metrics);
        assertEquals(GatewayOverloadController.OverloadState.NORMAL, controller.getState());
        assertEquals(1.0, controller.getBudgetFactor());

        // 2 个高载窗口尚不触发，第 3 个窗口进入 OVERLOAD
        var overloadSample = new GatewayOverloadController.LoadMetrics(0.85, 250L, 0.2, 0.01);
        assertEquals(GatewayOverloadController.OverloadState.NORMAL, controller.evaluate(overloadSample));
        assertEquals(GatewayOverloadController.OverloadState.NORMAL, controller.evaluate(overloadSample));
        assertEquals(GatewayOverloadController.OverloadState.OVERLOAD, controller.evaluate(overloadSample));
        assertEquals(0.35, controller.getBudgetFactor());

        // 达到硬上限 (>=95%) 无需等待窗口，立即进入 CRITICAL
        var criticalSample = new GatewayOverloadController.LoadMetrics(0.96, 400L, 0.4, 0.10);
        assertEquals(GatewayOverloadController.OverloadState.CRITICAL, controller.evaluate(criticalSample));
        assertEquals(0.10, controller.getBudgetFactor());

        // 连续 3 个健康窗口进入 RECOVERING，逐步放开预算直至 NORMAL
        var healthy = new GatewayOverloadController.LoadMetrics(0.20, 10L, 0.1, 0.0);
        assertEquals(GatewayOverloadController.OverloadState.CRITICAL, controller.evaluate(healthy));
        assertEquals(GatewayOverloadController.OverloadState.CRITICAL, controller.evaluate(healthy));
        assertEquals(GatewayOverloadController.OverloadState.RECOVERING, controller.evaluate(healthy));
        assertTrue(controller.getBudgetFactor() > 0.10);

        // 恢复期复发高载 -> 立即退回 OVERLOAD，防止震荡
        assertEquals(GatewayOverloadController.OverloadState.OVERLOAD, controller.evaluate(overloadSample));
        assertEquals(0.35, controller.getBudgetFactor());

        // 采样并上报到 Redis 与 Prometheus
        controller.sampleAndPublish();
        verify(valueOps).set(eq("im:server:load:7"), anyString(), anyLong(), eq(TimeUnit.SECONDS));
        String scrape = metrics.scrape();
        assertTrue(scrape.contains("im_server_overload_state"));
        assertTrue(scrape.contains("im_server_overload_budget_factor"));
    }
}
