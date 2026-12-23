package com.bx.imserver.netty;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMSendInfo;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 已序列化好的下行消息。群聊把同一条消息推给成百上千个连接、心跳应答或停机重连广播时只序列化一次，编码器直接复用字节
 */
public final class EncodedSendInfo {

    /** ObjectMapper 线程安全且构造代价高，必须全局复用 */
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 仅压测对照实验使用，默认 false 复用全局 MAPPER */
    public static volatile boolean FRESH_MAPPER_PER_FRAME = false;
    private static final EncodedSendInfo HEARTBEAT_PONG = buildHeartbeatPong();

    private final byte[] json;

    private EncodedSendInfo(byte[] json) {
        this.json = json;
    }

    private static EncodedSendInfo buildHeartbeatPong() {
        IMSendInfo<Object> sendInfo = new IMSendInfo<>();
        sendInfo.setCmd(IMCmdType.HEART_BEAT.code());
        return of(sendInfo);
    }

    public static EncodedSendInfo heartbeatPong() {
        return HEARTBEAT_PONG;
    }

    public static EncodedSendInfo of(IMSendInfo<?> sendInfo) {
        return new EncodedSendInfo(toJson(sendInfo));
    }

    public static byte[] toJson(IMSendInfo<?> sendInfo) {
        try {
            ObjectMapper mapper = FRESH_MAPPER_PER_FRAME ? new ObjectMapper() : MAPPER;
            return mapper.writeValueAsBytes(sendInfo);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("下行消息序列化失败", e);
        }
    }

    /** 调用方不得修改返回的数组 */
    public byte[] bytes() {
        return json;
    }

    public static byte[] bytesOf(Object msg) {
        return msg instanceof EncodedSendInfo encoded ? encoded.json : toJson((IMSendInfo<?>) msg);
    }

    public static boolean accepts(Object msg) {
        return msg instanceof IMSendInfo || msg instanceof EncodedSendInfo;
    }
}
