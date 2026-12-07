package com.bx.imserver.netty;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMHeartbeatInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.processor.HeartbeatProcessor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.util.AttributeKey;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class NettyPipelineOptimizationTest {

    @Test
    void statelessHandlersAreSharableAcrossMultipleChannels() {
        var wsEncoder = new com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder();
        var wsDecoder = new com.bx.imserver.netty.ws.endecode.MessageProtocolDecoder();
        var tcpEncoder = new com.bx.imserver.netty.tcp.endecode.MessageProtocolEncoder();
        var handler = new IMChannelHandler();

        assertTrue(wsEncoder.getClass().isAnnotationPresent(ChannelHandler.Sharable.class));
        assertTrue(wsDecoder.getClass().isAnnotationPresent(ChannelHandler.Sharable.class));
        assertTrue(tcpEncoder.getClass().isAnnotationPresent(ChannelHandler.Sharable.class));
        assertTrue(handler.getClass().isAnnotationPresent(ChannelHandler.Sharable.class));

        EmbeddedChannel ch1 = new EmbeddedChannel(wsEncoder, wsDecoder);
        EmbeddedChannel ch2 = new EmbeddedChannel(wsEncoder, wsDecoder);
        try {
            assertTrue(ch1.writeInbound(new TextWebSocketFrame("{\"cmd\":1,\"data\":{}}")));
            assertTrue(ch2.writeInbound(new TextWebSocketFrame("{\"cmd\":1,\"data\":{}}")));
            IMSendInfo<?> info1 = ch1.readInbound();
            IMSendInfo<?> info2 = ch2.readInbound();
            assertEquals(IMCmdType.HEART_BEAT.code(), info1.getCmd());
            assertEquals(IMCmdType.HEART_BEAT.code(), info2.getCmd());

            assertTrue(ch1.writeOutbound(EncodedSendInfo.heartbeatPong()));
            assertTrue(ch2.writeOutbound(EncodedSendInfo.heartbeatPong()));
            TextWebSocketFrame out1 = ch1.readOutbound();
            TextWebSocketFrame out2 = ch2.readOutbound();
            try {
                assertEquals("{\"cmd\":1,\"data\":null}", out1.text());
                assertEquals("{\"cmd\":1,\"data\":null}", out2.text());
            } finally {
                out1.release();
                out2.release();
            }
        } finally {
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
        }
    }

    @Test
    void heartbeatProcessorUsesPreEncodedPongAndNoReflectionTransform() {
        RedisMQTemplate redisMQTemplate = mock(RedisMQTemplate.class);
        HeartbeatProcessor processor = new HeartbeatProcessor(redisMQTemplate);

        IMHeartbeatInfo h1 = processor.transForm(Map.of());
        IMHeartbeatInfo h2 = processor.transForm(null);
        assertNotNull(h1);
        assertSame(h1, h2);

        var wsEncoder = new com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder();
        EmbeddedChannel ch = new EmbeddedChannel(wsEncoder);
        try {
            processor.process(ch.pipeline().firstContext(), h1);
            TextWebSocketFrame pong = ch.readOutbound();
            try {
                assertNotNull(pong);
                assertEquals("{\"cmd\":1,\"data\":null}", pong.text());
            } finally {
                pong.release();
            }
            Long times = ch.attr(AttributeKey.<Long>valueOf(ChannelAttrKey.HEARTBEAT_TIMES)).get();
            assertEquals(1L, times);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void tcpDecoderDecodesFrameWithoutLeakingByteBuf() {
        var tcpEncoder = new com.bx.imserver.netty.tcp.endecode.MessageProtocolEncoder();
        var tcpDecoder = new com.bx.imserver.netty.tcp.endecode.MessageProtocolDecoder();
        EmbeddedChannel ch = new EmbeddedChannel(tcpEncoder, tcpDecoder);
        try {
            byte[] payload = "{\"cmd\":1,\"data\":null}".getBytes(StandardCharsets.UTF_8);
            ByteBuf frame = Unpooled.buffer(8 + payload.length);
            frame.writeLong(payload.length);
            frame.writeBytes(payload);

            assertTrue(ch.writeInbound(frame));
            assertEquals(0, frame.refCnt());
            IMSendInfo<?> decoded = ch.readInbound();
            assertNotNull(decoded);
            assertEquals(IMCmdType.HEART_BEAT.code(), decoded.getCmd());

            assertTrue(ch.writeOutbound(EncodedSendInfo.heartbeatPong()));
            ByteBuf encoded = ch.readOutbound();
            try {
                long len = encoded.readLong();
                String body = encoded.readCharSequence((int) len, CharsetUtil.UTF_8).toString();
                assertEquals("{\"cmd\":1,\"data\":null}", body);
            } finally {
                encoded.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
