package com.bx.imcommon.model;

import lombok.Data;

import java.util.List;

/**
 * 客户端送达回执：im-server 收到客户端上行的回执后，补上连接所属的用户和终端再转发给业务层
 */
@Data
public class IMDeliveryAck {

    /**
     * 回执所属用户（取自连接属性，不信任客户端上报）
     */
    private Long userId;

    /**
     * 回执所属终端
     */
    private Integer terminal;

    /**
     * 已收到的私聊消息 id
     */
    private List<Long> ids;

}
