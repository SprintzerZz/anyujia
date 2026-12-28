package com.bx.imcommon.model;

import lombok.Data;

@Data
public class IMSendResult<T> {

    /**
     * 发送方
     */
    private IMUserInfo sender;

    /**
     * 接收方
     */
    private IMUserInfo receiver;

    /**
     * 发送状态编码 IMSendCode
     */
    private Integer code;

    /**
     * 消息内容
     */
    private T data;

    /**
     * P1-09 实际写入该接收终端 Channel 的连接代次
     */
    private String connGen;

}
