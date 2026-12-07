package com.bx.imserver.netty.tcp.endecode;

import com.bx.imcommon.model.IMSendInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.ReplayingDecoder;
import io.netty.util.CharsetUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

@Slf4j
public class MessageProtocolDecoder extends ReplayingDecoder<Void> {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final long MAX_FRAME_BYTES = 10L * 1024 * 1024;

    @Override
    protected void decode(ChannelHandlerContext channelHandlerContext, ByteBuf byteBuf, List<Object> list) throws Exception {
        // 获取到包的长度
        long length = byteBuf.readLong();
        if (length < 0 || length > MAX_FRAME_BYTES) {
            throw new CorruptedFrameException("非法TCP消息长度: " + length);
        }
        // 转成IMSendInfo，并确保释放子 ByteBuf 防止直接内存泄漏
        ByteBuf contentBuf = byteBuf.readBytes((int) length);
        try {
            String content = contentBuf.toString(CharsetUtil.UTF_8);
            IMSendInfo sendInfo = OBJECT_MAPPER.readValue(content, IMSendInfo.class);
            list.add(sendInfo);
        } finally {
            contentBuf.release();
        }
    }
}
