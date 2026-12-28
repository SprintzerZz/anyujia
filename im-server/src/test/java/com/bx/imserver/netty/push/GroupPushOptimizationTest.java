package com.bx.imserver.netty.push;

import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.model.IMBatchSendResult;
import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imserver.lifecycle.GracefulShutdown;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import com.bx.imserver.netty.processor.GroupMessageProcessor;
import com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-04（断连日志治理）、P3-05（成功回执精简）、P3-06（EventLoop 分组批量写入）与 P3-07（Flush 合并）单元测试。
 */
class GroupPushOptimizationTest {

    private final List<IMUserInfo> registeredUsers = new ArrayList<>();
    private final List<EmbeddedChannel> channelsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (IMUserInfo user : registeredUsers) {
            UserChannelCtxMap.removeChannelCtx(user.getId(), user.getTerminal());
        }
        registeredUsers.clear();
        for (EmbeddedChannel ch : channelsToClose) {
            if (ch.isOpen()) {
                ch.finishAndReleaseAll();
            }
        }
        channelsToClose.clear();
    }

    private ServerPrometheusMetrics newMetrics() {
        GracefulShutdown gs = mock(GracefulShutdown.class);
        when(gs.isDraining()).thenReturn(false);
        ServerPrometheusMetrics metrics = new ServerPrometheusMetrics(gs);
        metrics.init();
        return metrics;
    }

    private EmbeddedChannel registerUserChannel(long userId, int terminal, io.netty.channel.ChannelHandler... extra) {
        io.netty.channel.ChannelHandler[] handlers = new io.netty.channel.ChannelHandler[extra.length + 1];
        handlers[0] = new MessageProtocolEncoder();
        System.arraycopy(extra, 0, handlers, 1, extra.length);
        EmbeddedChannel ch = new EmbeddedChannel(handlers);
        UserChannelCtxMap.addChannelCtx(userId, terminal, ch.pipeline().firstContext());
        registeredUsers.add(new IMUserInfo(userId, terminal));
        channelsToClose.add(ch);
        return ch;
    }

    private IMRecvInfo buildGroupRecv(long senderId, List<IMUserInfo> receivers, Object data) {
        IMRecvInfo recv = new IMRecvInfo();
        recv.setSender(new IMUserInfo(senderId, 0));
        recv.setReceivers(receivers);
        recv.setServiceName("im-platform");
        recv.setSendResult(true);
        recv.setData(data);
        return recv;
    }

    private EncodedSendInfo encodedGroupFrame(Object data) {
        com.bx.imcommon.model.IMSendInfo<Object> info = new com.bx.imcommon.model.IMSendInfo<>();
        info.setCmd(4);
        info.setData(data);
        return EncodedSendInfo.of(info);
    }

    @Test
    void p304FailureLogAggregatorClassifiesAndSummarizesWithoutStorm() {
        GroupPushProperties props = new GroupPushProperties();
        ServerPrometheusMetrics metrics = newMetrics();
        PushFailureLogAggregator aggregator = new PushFailureLogAggregator(props, metrics);

        assertEquals(PushFailureLogAggregator.FailureCategory.CLOSED_CHANNEL,
                PushFailureLogAggregator.classify(new ClosedChannelException()));
        assertEquals(PushFailureLogAggregator.FailureCategory.CLOSED_CHANNEL,
                PushFailureLogAggregator.classify(new IOException("Connection reset by peer")));
        assertEquals(PushFailureLogAggregator.FailureCategory.CLOSED_CHANNEL,
                PushFailureLogAggregator.classify(new IOException("Broken pipe")));
        assertEquals(PushFailureLogAggregator.FailureCategory.UNKNOWN_ERROR,
                PushFailureLogAggregator.classify(new IllegalStateException("unexpected state")));

        for (int i = 0; i < 500; i++) {
            aggregator.recordFailure(new ClosedChannelException(), 1L, (long) (1000 + i));
        }
        aggregator.recordCategory(PushFailureLogAggregator.FailureCategory.CHANNEL_INACTIVE, 12);
        aggregator.recordFailure(new IllegalStateException("first unknown"), 1L, 2001L);
        aggregator.recordFailure(new IllegalArgumentException("second unknown"), 1L, 2002L);

        PushFailureLogAggregator.SummarySnapshot summary = aggregator.flushSummary();
        assertEquals(500, summary.closedChannel());
        assertEquals(12, summary.channelInactive());
        assertEquals(2, summary.unknownError());
        assertNotNull(summary.firstUnknownSample());
        assertEquals("java.lang.IllegalStateException", summary.firstUnknownSample().exceptionClass());
        assertEquals(2001L, summary.firstUnknownSample().receiverId());

        // 窗口已重置
        PushFailureLogAggregator.SummarySnapshot next = aggregator.flushSummary();
        assertEquals(0, next.total());
        assertNull(next.firstUnknownSample());

        String scrape = metrics.scrape();
        assertTrue(scrape.contains("im_server_push_failures_total"));
        assertTrue(scrape.contains("category=\"closed_channel\""));
    }

    @Test
    void p305FailureOnlyModeSkipsSuccessResultWhilePreservingOfflineAndWriteFailures() {
        GroupPushProperties props = new GroupPushProperties();
        props.setResultMode(PushResultMode.FAILURE_ONLY);
        props.setEventLoopBatchEnabled(true);
        props.setFlushCoalesceEnabled(false);

        ServerPrometheusMetrics metrics = newMetrics();
        PushFailureLogAggregator aggregator = new PushFailureLogAggregator(props, metrics);
        ChannelFlushCoalescer coalescer = new ChannelFlushCoalescer(props, metrics);
        GroupPushDispatcher dispatcher = new GroupPushDispatcher(props, coalescer, aggregator, metrics);
        MQPublisher publisher = mock(MQPublisher.class);
        GroupMessageProcessor processor = new GroupMessageProcessor(publisher, props, dispatcher, aggregator, metrics);

        EmbeddedChannel okCh = registerUserChannel(101L, 0);
        EmbeddedChannel failCh = registerUserChannel(102L, 0, new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                promise.setFailure(new ClosedChannelException());
            }
        });
        IMUserInfo okUser = new IMUserInfo(101L, 0);
        IMUserInfo failUser = new IMUserInfo(102L, 0);
        IMUserInfo offlineUser = new IMUserInfo(103L, 1); // App 离线，不在 UserChannelCtxMap

        processor.process(buildGroupRecv(1L, List.of(okUser, failUser, offlineUser), Map.of("id", 9001L)));
        okCh.runPendingTasks();
        failCh.runPendingTasks();

        ArgumentCaptor<IMBatchSendResult> resultCaptor = ArgumentCaptor.forClass(IMBatchSendResult.class);
        // 仅回传 NOT_FIND_CHANNEL（离线）与 UNKONW_ERROR（写失败），共 2 次，绝不回传 SUCCESS
        verify(publisher, timeout(2000).times(2)).sendAsync(anyString(), resultCaptor.capture());
        List<Integer> codes = resultCaptor.getAllValues().stream().map(IMBatchSendResult::getCode).toList();
        assertTrue(codes.contains(IMSendCode.NOT_FIND_CHANNEL.code()));
        assertTrue(codes.contains(IMSendCode.UNKONW_ERROR.code()));
        assertTrue(!codes.contains(IMSendCode.SUCCESS.code()));

        // 本地 Prometheus 指标依然完整统计成功/离线/失败
        String scrape = metrics.scrape();
        assertTrue(scrape.contains("im_server_push_results_total{outcome=\"success\"} 1.0"));
        assertTrue(scrape.contains("im_server_push_results_total{outcome=\"not_find_channel\"} 1.0"));
        assertTrue(scrape.contains("im_server_push_results_total{outcome=\"write_failed\"} 1.0"));

        // 正常连接依然收到了下行消息帧
        TextWebSocketFrame frame = okCh.readOutbound();
        assertNotNull(frame);
        frame.release();
    }

    @Test
    void p305AllModeAndNoneModeRespectResultPolicy() {
        ServerPrometheusMetrics metrics = newMetrics();

        // 1. ALL 模式回传 SUCCESS
        GroupPushProperties allProps = new GroupPushProperties();
        allProps.setResultMode(PushResultMode.ALL);
        allProps.setFlushCoalesceEnabled(false);
        PushFailureLogAggregator agg = new PushFailureLogAggregator(allProps, metrics);
        GroupPushDispatcher allDisp = new GroupPushDispatcher(allProps, new ChannelFlushCoalescer(allProps, metrics), agg, metrics);
        MQPublisher allPub = mock(MQPublisher.class);
        GroupMessageProcessor allProc = new GroupMessageProcessor(allPub, allProps, allDisp, agg, metrics);

        EmbeddedChannel ch = registerUserChannel(201L, 0);
        allProc.process(buildGroupRecv(1L, List.of(new IMUserInfo(201L, 0)), Map.of("id", 1L)));
        ch.runPendingTasks();

        ArgumentCaptor<IMBatchSendResult> captor = ArgumentCaptor.forClass(IMBatchSendResult.class);
        verify(allPub, timeout(2000).times(1)).sendAsync(anyString(), captor.capture());
        assertEquals(IMSendCode.SUCCESS.code(), captor.getValue().getCode());
        TextWebSocketFrame f1 = ch.readOutbound();
        assertNotNull(f1);
        f1.release();

        // 2. NONE 模式不发任何 Kafka 结果
        GroupPushProperties noneProps = new GroupPushProperties();
        noneProps.setResultMode(PushResultMode.NONE);
        noneProps.setFlushCoalesceEnabled(false);
        GroupPushDispatcher noneDisp = new GroupPushDispatcher(noneProps, new ChannelFlushCoalescer(noneProps, metrics), agg, metrics);
        MQPublisher nonePub = mock(MQPublisher.class);
        GroupMessageProcessor noneProc = new GroupMessageProcessor(nonePub, noneProps, noneDisp, agg, metrics);

        noneProc.process(buildGroupRecv(1L, List.of(new IMUserInfo(201L, 0), new IMUserInfo(202L, 1)), Map.of("id", 2L)));
        ch.runPendingTasks();
        verify(nonePub, never()).sendAsync(anyString(), any());
        TextWebSocketFrame f2 = ch.readOutbound();
        assertNotNull(f2);
        f2.release();
    }

    @Test
    void p306ChunkedEventLoopBatchPreservesStrictFifoOrderAndBoundsQueue() throws Exception {
        GroupPushProperties props = new GroupPushProperties();
        props.setEventLoopBatchEnabled(true);
        props.setEventLoopChunkSize(2); // 每轮只写 2 个目标，强制分多轮续跑
        props.setMaxPendingTargetsPerLoop(100);
        props.setFlushCoalesceEnabled(false);

        ServerPrometheusMetrics metrics = newMetrics();
        PushFailureLogAggregator agg = new PushFailureLogAggregator(props, metrics);
        GroupPushDispatcher dispatcher = new GroupPushDispatcher(props, new ChannelFlushCoalescer(props, metrics), agg, metrics);

        EventLoop sharedLoop = new DefaultEventLoop();
        try {
            // 构造 4 个绑定在同一 EventLoop 上的模拟通道，记录每条通道收到的消息顺序
            List<List<String>> receivedByTarget = new ArrayList<>();
            List<GroupPushDispatcher.ChannelTarget> targets = new ArrayList<>();
            CountDownLatch allWritten = new CountDownLatch(8); // 2 条消息 × 4 个目标

            for (int i = 0; i < 4; i++) {
                List<String> seq = new ArrayList<>();
                receivedByTarget.add(seq);
                IMUserInfo u = new IMUserInfo(300L + i, 0);
                io.netty.channel.Channel ch = mock(io.netty.channel.Channel.class);
                ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
                when(ctx.channel()).thenReturn(ch);
                when(ch.eventLoop()).thenReturn(sharedLoop);
                when(ch.isActive()).thenReturn(true);
                when(ch.writeAndFlush(any())).thenAnswer(inv -> {
                    EncodedSendInfo enc = inv.getArgument(0);
                    seq.add(new String(enc.bytes()));
                    io.netty.channel.DefaultChannelPromise p = new io.netty.channel.DefaultChannelPromise(ch, sharedLoop);
                    p.setSuccess();
                    return p;
                });
                UserChannelCtxMap.addChannelCtx(u.getId(), u.getTerminal(), ctx);
                registeredUsers.add(u);
                targets.add(new GroupPushDispatcher.ChannelTarget(u, ctx));
            }

            GroupPushDispatcher.PushCallback cb = new GroupPushDispatcher.PushCallback() {
                @Override
                public void onWriteSuccess(IMUserInfo receiver) {
                    allWritten.countDown();
                }

                @Override
                public void onNotFindChannel(IMUserInfo receiver) {
                    allWritten.countDown();
                }

                @Override
                public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
                    allWritten.countDown();
                }
            };

            IMRecvInfo m1 = buildGroupRecv(1L, targets.stream().map(GroupPushDispatcher.ChannelTarget::receiver).toList(), "M1");
            IMRecvInfo m2 = buildGroupRecv(1L, targets.stream().map(GroupPushDispatcher.ChannelTarget::receiver).toList(), "M2");
            EncodedSendInfo e1 = encodedGroupFrame("M1");
            EncodedSendInfo e2 = encodedGroupFrame("M2");

            // 连续提交 M1 和 M2：即使 M1 分 2 轮（每轮 2 个目标），M2 绝不可越过 M1
            dispatcher.dispatch(m1, targets, e1, true, cb);
            dispatcher.dispatch(m2, targets, e2, true, cb);

            assertTrue(allWritten.await(5, TimeUnit.SECONDS));
            // 成功回调可能在 writeSingleTarget 内同步执行，等当前分片释放预算并出队。
            sharedLoop.submit(() -> {}).get(5, TimeUnit.SECONDS);
            for (List<String> seq : receivedByTarget) {
                assertEquals(2, seq.size());
                assertTrue(seq.get(0).contains("\"M1\""));
                assertTrue(seq.get(1).contains("\"M2\""));
            }
            assertEquals(0L, dispatcher.getTotalQueuedTargets());
            assertEquals(0L, dispatcher.getTotalQueuedBytes());
        } finally {
            sharedLoop.shutdownGracefully().syncUninterruptibly();
        }
    }

    @Test
    void p306BoundedQueueRejectsOverflowAndFreesBudget() {
        GroupPushProperties props = new GroupPushProperties();
        props.setMaxPendingTargetsPerLoop(2);
        props.setFlushCoalesceEnabled(false);

        ServerPrometheusMetrics metrics = newMetrics();
        PushFailureLogAggregator agg = new PushFailureLogAggregator(props, metrics);
        GroupPushDispatcher dispatcher = new GroupPushDispatcher(props, new ChannelFlushCoalescer(props, metrics), agg, metrics);

        EmbeddedChannel ch1 = registerUserChannel(401L, 0);
        EmbeddedChannel ch2 = registerUserChannel(402L, 0);
        // 两者使用同一 EmbeddedEventLoop：通过共享 ch1 测试单 EventLoop 队列满载拒绝
        IMUserInfo u1 = new IMUserInfo(401L, 0);
        List<GroupPushDispatcher.ChannelTarget> batch1 = List.of(
                new GroupPushDispatcher.ChannelTarget(u1, ch1.pipeline().firstContext()),
                new GroupPushDispatcher.ChannelTarget(u1, ch1.pipeline().firstContext()));
        List<GroupPushDispatcher.ChannelTarget> batch2 = List.of(
                new GroupPushDispatcher.ChannelTarget(u1, ch1.pipeline().firstContext()));

        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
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
                fail.incrementAndGet();
            }
        };

        IMRecvInfo recv = buildGroupRecv(1L, List.of(u1), "overflow");
        EncodedSendInfo enc = encodedGroupFrame("overflow");

        // batch1 占满 2/2 配额且尚未执行 runPendingTasks；batch2 必须被有界队列拒绝
        dispatcher.dispatch(recv, batch1, enc, true, cb);
        dispatcher.dispatch(recv, batch2, enc, true, cb);
        assertEquals(1, fail.get());
        assertEquals(2L, dispatcher.getTotalQueuedTargets());

        ch1.runPendingTasks();
        assertEquals(2, ok.get());
        assertEquals(0L, dispatcher.getTotalQueuedTargets());
        assertEquals(0L, dispatcher.getTotalQueuedBytes());
        assertNotNull(ch2);
    }

    @Test
    void p307FlushCoalescerTriggersOnMaxFramesTimerAndBeforeClose() {
        GroupPushProperties props = new GroupPushProperties();
        props.setFlushCoalesceEnabled(true);
        props.setFlushCoalesceMaxFrames(4);
        props.setFlushCoalesceDelayMs(2);

        ServerPrometheusMetrics metrics = newMetrics();
        ChannelFlushCoalescer coalescer = new ChannelFlushCoalescer(props, metrics);

        AtomicInteger flushCount = new AtomicInteger();
        EmbeddedChannel ch = new EmbeddedChannel(
                new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void flush(ChannelHandlerContext ctx) throws Exception {
                        flushCount.incrementAndGet();
                        super.flush(ctx);
                    }
                },
                new MessageProtocolEncoder());
        ch.freezeTime();
        channelsToClose.add(ch);

        EncodedSendInfo frame = encodedGroupFrame("coalesce");

        // 1. 写入 3 帧（< maxFrames=4）：尚不立即 flush
        for (int i = 0; i < 3; i++) {
            ch.write(frame);
            coalescer.markDirty(ch);
        }
        assertEquals(0, flushCount.get());
        assertNull(ch.readOutbound());

        // 2. 第 4 帧达到阈值 -> 立即触发 1 次合并 flush，4 帧全部刷出
        ch.write(frame);
        coalescer.markDirty(ch);
        assertEquals(1, flushCount.get());
        for (int i = 0; i < 4; i++) {
            TextWebSocketFrame out = ch.readOutbound();
            assertNotNull(out);
            out.release();
        }

        // 3. 低流量尾帧（仅写 1 帧）-> 由 2ms 定时器兜底刷出
        ch.write(frame);
        coalescer.markDirty(ch);
        assertEquals(1, flushCount.get());
        ch.advanceTimeBy(5, TimeUnit.MILLISECONDS);
        ch.runScheduledPendingTasks();
        assertEquals(2, flushCount.get());
        TextWebSocketFrame tail = ch.readOutbound();
        assertNotNull(tail);
        tail.release();

        // 4. 关闭连接前 flushBeforeClose 立即刷出挂起帧
        ch.write(frame);
        coalescer.markDirty(ch);
        assertEquals(2, flushCount.get());
        ChannelFlushCoalescer.flushBeforeClose(ch);
        assertEquals(3, flushCount.get());
        TextWebSocketFrame closing = ch.readOutbound();
        assertNotNull(closing);
        closing.release();

        String scrape = metrics.scrape();
        assertTrue(scrape.contains("im_server_push_flush_coalesced_total{reason=\"max_frames\"} 1.0"), scrape);
        assertTrue(scrape.contains("im_server_push_flush_coalesced_total{reason=\"timer\"} 1.0"), scrape);
    }
}
