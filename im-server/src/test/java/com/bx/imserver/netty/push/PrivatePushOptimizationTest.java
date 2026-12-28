package com.bx.imserver.netty.push;

import com.alibaba.fastjson.JSONObject;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.model.IMBatchSendResult;
import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imserver.lifecycle.GracefulShutdown;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import com.bx.imserver.netty.processor.PrivateMessageProcessor;
import com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-10 / P4-11 私聊网关推送优化、轻量结果回传与慢连接 privateTails 背压降级单元测试。
 */
class PrivatePushOptimizationTest {

    @AfterEach
    void cleanupChannels() {
        UserChannelCtxMap.removeChannelCtx(202L, 0);
        UserChannelCtxMap.removeChannelCtx(202L, 1);
    }

    private ServerPrometheusMetrics newMetrics() {
        GracefulShutdown gs = mock(GracefulShutdown.class);
        when(gs.isDraining()).thenReturn(false);
        ServerPrometheusMetrics m = new ServerPrometheusMetrics(gs);
        m.init();
        return m;
    }

    @Test
    void privateProcessorDispatchesViaEventLoopAndSendsLightweightSuccessResult() {
        MQPublisher mqPublisher = mock(MQPublisher.class);
        when(mqPublisher.sendAsync(anyString(), any(), any())).thenReturn(CompletableFuture.completedFuture(null));

        GroupPushProperties props = new GroupPushProperties();
        props.setEventLoopBatchEnabled(true);
        props.setFlushCoalesceEnabled(false); // immediate flush in EmbeddedChannel test
        props.setBackpressureEnabled(true);

        ServerPrometheusMetrics metrics = newMetrics();
        ChannelFlushCoalescer coalescer = new ChannelFlushCoalescer(props, metrics);
        PushFailureLogAggregator logAggregator = new PushFailureLogAggregator(props, metrics);
        SlowChannelBackpressureManager bp = new SlowChannelBackpressureManager(props, coalescer, logAggregator, metrics, System::currentTimeMillis);
        GroupPushDispatcher dispatcher = new GroupPushDispatcher(props, coalescer, logAggregator, bp, metrics);
        PrivateMessageProcessor processor = new PrivateMessageProcessor(mqPublisher, props, dispatcher, logAggregator, metrics);

        EmbeddedChannel webCh = new EmbeddedChannel(new MessageProtocolEncoder());
        try {
            webCh.attr(io.netty.util.AttributeKey.<String>valueOf(com.bx.imserver.constant.ChannelAttrKey.CONN_GEN))
                    .set("1700000000000_42_ch1");
            UserChannelCtxMap.addChannelCtx(202L, 0, webCh.pipeline().firstContext());

            JSONObject vo = new JSONObject();
            vo.put("id", 9001L);
            vo.put("seqNo", 33L);
            vo.put("sendId", 101L);
            vo.put("recvId", 202L);
            vo.put("type", 0);
            vo.put("content", "very-long-private-body-should-not-echo-on-success");

            IMRecvInfo recvInfo = new IMRecvInfo();
            recvInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
            recvInfo.setSender(new IMUserInfo(101L, 0));
            recvInfo.setReceivers(List.of(new IMUserInfo(202L, 0), new IMUserInfo(202L, 1)));
            recvInfo.setServiceName("im-platform");
            recvInfo.setSendResult(true);
            recvInfo.setData(vo);

            processor.process(recvInfo);
            webCh.runPendingTasks();

            TextWebSocketFrame out = webCh.readOutbound();
            assertNotNull(out);
            assertTrue(out.text().contains("\"cmd\":3"));
            assertTrue(out.text().contains("very-long-private-body"));
            out.release();

            // Verify two direct sendAsync calls: NOT_FIND_CHANNEL (full payload) + SUCCESS (lightweight {id, recvId} + connGen)
            ArgumentCaptor<Object> payloadCaptor = ArgumentCaptor.forClass(Object.class);
            verify(mqPublisher, org.mockito.Mockito.times(2)).sendAsync(anyString(), any(), payloadCaptor.capture());

            IMBatchSendResult<?> notFind = (IMBatchSendResult<?>) payloadCaptor.getAllValues().get(0);
            assertEquals(IMSendCode.NOT_FIND_CHANNEL.code(), notFind.getCode());
            assertEquals(vo, notFind.getData());

            IMBatchSendResult<?> okResult = (IMBatchSendResult<?>) payloadCaptor.getAllValues().get(1);
            assertEquals(IMSendCode.SUCCESS.code(), okResult.getCode());
            assertNotNull(okResult.getReceiverConnGens(), "P1-09: SUCCESS result must propagate written Channel connGen");
            assertEquals("1700000000000_42_ch1", okResult.getReceiverConnGens().get("202:0"));
            @SuppressWarnings("unchecked")
            Map<String, Object> slim = (Map<String, Object>) okResult.getData();
            assertEquals(9001L, slim.get("id"));
            assertEquals(202L, slim.get("recvId"));
            assertFalse(slim.containsKey("content"), "SUCCESS result should strip full message content");
        } finally {
            webCh.finishAndReleaseAll();
        }
    }

    @Test
    void extractPrivateRecoverableIdentityDistinguishesPersistedMessagesFromWebRtcSignals() {
        JSONObject textMsg = new JSONObject();
        textMsg.put("id", 500L);
        textMsg.put("seqNo", 25L);
        textMsg.put("sendId", 101L);
        textMsg.put("recvId", 202L);
        textMsg.put("type", 0); // TEXT

        // Receiver 202 sees peerUserId = 101
        var forRecv = SlowChannelBackpressureManager.extractPrivateRecoverableIdentity(textMsg, 202L);
        assertNotNull(forRecv);
        assertTrue(forRecv.isPrivate());
        assertEquals(101L, forRecv.peerUserId());
        assertEquals(25L, forRecv.seqNo());

        // Sender self-sync (receiverUserId=101) sees peerUserId = 202
        var forSelf = SlowChannelBackpressureManager.extractPrivateRecoverableIdentity(textMsg, 101L);
        assertNotNull(forSelf);
        assertEquals(202L, forSelf.peerUserId());
        assertEquals(25L, forSelf.seqNo());

        // WebRTC signal (type=100) MUST NOT be recoverable / degraded
        JSONObject rtcSignal = new JSONObject();
        rtcSignal.put("id", 501L);
        rtcSignal.put("seqNo", 26L);
        rtcSignal.put("sendId", 101L);
        rtcSignal.put("recvId", 202L);
        rtcSignal.put("type", 100); // RTC_CALL_VOICE
        assertNull(SlowChannelBackpressureManager.extractPrivateRecoverableIdentity(rtcSignal, 202L));

        // Friend online notification (type=82) MUST NOT be degraded
        JSONObject friendOnline = new JSONObject();
        friendOnline.put("sendId", 101L);
        friendOnline.put("recvId", 202L);
        friendOnline.put("type", 82);
        assertNull(SlowChannelBackpressureManager.extractPrivateRecoverableIdentity(friendOnline, 202L));
    }

    @Test
    void slowChannelDegradesPrivateMessagesAndSendsPrivateTailsSyncHintOnRecovery() {
        GroupPushProperties props = new GroupPushProperties();
        props.setBackpressureEnabled(true);
        props.setSlowDegradeAfterMs(1000L);
        props.setSlowCloseAfterMs(10_000L);
        props.setAllowDegradeToSync(true);

        AtomicLong now = new AtomicLong(1000L);
        ServerPrometheusMetrics metrics = newMetrics();
        SlowChannelBackpressureManager manager = new SlowChannelBackpressureManager(
                props, new ChannelFlushCoalescer(props, metrics), new PushFailureLogAggregator(props, metrics), metrics, now::get);

        EmbeddedChannel ch = new EmbeddedChannel(new MessageProtocolEncoder());
        ch.config().setWriteBufferWaterMark(new WriteBufferWaterMark(16, 32));
        IMSendInfo<Object> pad = new IMSendInfo<>();
        pad.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
        pad.setData(Map.of("id", 1L, "seqNo", 1L, "pad", "0123456789abcdefghijklmnopqrstuvwxyz0123456789"));
        ch.write(EncodedSendInfo.of(pad));
        assertFalse(ch.isWritable());

        try {
            IMUserInfo user = new IMUserInfo(202L, 0);
            GroupPushDispatcher.PushCallback noop = new GroupPushDispatcher.PushCallback() {
                @Override public void onWriteSuccess(IMUserInfo r) {}
                @Override public void onNotFindChannel(IMUserInfo r) {}
                @Override public void onWriteFailure(IMUserInfo r, Throwable c) {}
            };

            assertEquals(SlowChannelBackpressureManager.WriteDecision.BUFFERED,
                    manager.handleOutbound(ch, EncodedSendInfo.of(pad), 128,
                            user, 101L, SlowChannelBackpressureManager.RecoverableIdentity.forPrivate(101L, 24L), noop));

            now.set(2200L);
            assertEquals(SlowChannelBackpressureManager.WriteDecision.DEGRADED_TO_SYNC,
                    manager.handleOutbound(ch, EncodedSendInfo.of(pad), 128,
                            user, 101L, SlowChannelBackpressureManager.RecoverableIdentity.forPrivate(101L, 25L), noop));
            assertEquals(0L, manager.getGlobalBufferedBytes());

            // Recover writability -> cmd=8 carries privateTails: {"101": 25}
            ch.flush();
            TextWebSocketFrame first = ch.readOutbound();
            first.release();
            manager.onWritabilityChanged(ch);

            TextWebSocketFrame hint = ch.readOutbound();
            assertNotNull(hint);
            assertTrue(hint.text().contains("\"cmd\":8"));
            assertTrue(hint.text().contains("\"privateTails\""));
            assertTrue(hint.text().contains("\"101\":25"));
            hint.release();
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
