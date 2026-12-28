package com.bx.imserver.constant;

public final class ChannelAttrKey {

    private ChannelAttrKey() {
    }

    /**
     * 用户ID
     */
    public static final String USER_ID = "USER_ID";
    /**
     * 终端类型
     */
    public static final String TERMINAL_TYPE = "TERMINAL_TYPE";


    /**
     *设备id
     */
    public static final String DEVICE_ID = "DEVICE_ID";

    /**
     * 心跳次数
     */
    public static final String HEARTBEAT_TIMES = "HEARTBEAT_TIMES";

    /**
     * P4-07 连接代次标识（每次登录建连生成单调时间戳+Channel短ID，防旧连接迟到ACK干扰新连接）
     */
    public static final String CONN_GEN = "CONN_GEN";

}
