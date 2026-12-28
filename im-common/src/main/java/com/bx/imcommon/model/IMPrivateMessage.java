package com.bx.imcommon.model;

import com.bx.imcommon.enums.IMTerminalType;
import lombok.Data;

import java.util.List;


@Data
public class IMPrivateMessage<T> {

    /**
     * 发送方
     */
    private IMUserInfo sender;

    /**
     * 接收者id
     */
    private Long recvId;


    /**
     * 接收者终端类型,默认全部有效终端（不含 UNKNOW）
     */
    private List<Integer> recvTerminals = IMTerminalType.validCodes();

    /**
     * 是否同步消息给自己的其他终端,默认true
     */
    private Boolean sendToSelf = true;

    /**
     * 是否需要回推发送结果,默认true
     */
    private Boolean sendResult = true;

    /**
     * 消息内容
     */
    private T data;

    /**
     * Kafka 分区路由键（统一格式 p:{minId}_{maxId}），保证同一会话优先路由到固定分区与发布线程
     */
    private String routeKey;


}
