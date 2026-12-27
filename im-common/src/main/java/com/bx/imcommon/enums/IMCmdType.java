package com.bx.imcommon.enums;

import lombok.AllArgsConstructor;

@AllArgsConstructor
public enum IMCmdType {

    /**
     * 登录
     */
    LOGIN(0, "登录"),
    /**
     * 心跳
     */
    HEART_BEAT(1, "心跳"),
    /**
     * 强制下线
     */
    FORCE_LOGOUT(2, "强制下线"),
    /**
     * 私聊消息
     */
    PRIVATE_MESSAGE(3, "私聊消息"),
    /**
     * 群发消息
     */
    GROUP_MESSAGE(4, "群发消息"),
    /**
     * 系统消息
     */
    SYSTEM_MESSAGE(5,"系统消息"),
    /**
     * 服务端即将下线,通知客户端重连到其他节点
     */
    RECONNECT(6, "重连通知"),
    /**
     * 客户端上行：私聊消息送达回执
     */
    DELIVERY_ACK(7, "送达回执"),
    /**
     * 服务端下行：慢连接恢复可写后的尾部序号核对提示
     */
    SYNC_HINT(8, "同步核对提示");


    private final Integer code;

    private final String desc;


    public static IMCmdType fromCode(Integer code) {
        for (IMCmdType typeEnum : values()) {
            if (typeEnum.code.equals(code)) {
                return typeEnum;
            }
        }
        return null;
    }


    public Integer code() {
        return this.code;
    }


}

