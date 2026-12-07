package com.bx.imserver.netty.ws.endecode;

import com.bx.imserver.netty.EncodedSendInfo;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

import java.util.List;

@ChannelHandler.Sharable
public class MessageProtocolEncoder extends MessageToMessageEncoder<Object> {

    @Override
    public boolean acceptOutboundMessage(Object msg) {
        return EncodedSendInfo.accepts(msg);
    }

    @Override
    protected void encode(ChannelHandlerContext channelHandlerContext, Object msg, List<Object> list) {
        list.add(new TextWebSocketFrame(Unpooled.wrappedBuffer(EncodedSendInfo.bytesOf(msg))));
    }
}
