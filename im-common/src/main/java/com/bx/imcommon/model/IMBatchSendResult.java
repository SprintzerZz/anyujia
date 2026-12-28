package com.bx.imcommon.model;

import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class IMBatchSendResult<T> {

    /**
     * 发送方
     */
    private IMUserInfo sender;

    /**
     * 接收方
     */
    private List<IMUserInfo> receivers;

    /**
     * 发送状态编码 IMSendCode
     */
    private Integer code;

    /**
     * 消息内容
     */
    private T data;

    /**
     * P1-09 实际写入各接收终端 Channel 的连接代次映射（key = userId:terminal, value = connGen）
     */
    private Map<String, String> receiverConnGens;

}
