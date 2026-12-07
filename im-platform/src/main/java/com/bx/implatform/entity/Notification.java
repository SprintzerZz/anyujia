package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 站内通知
 */
@Data
@TableName("rent_notification")
public class Notification {

    @TableId
    private Long id;

    /**
     * 接收用户id
     */
    private Long userId;

    /**
     * 类型 NotificationType
     */
    private Integer type;

    /**
     * 标题
     */
    private String title;

    /**
     * 内容
     */
    private String content;

    /**
     * 关联业务id
     */
    private Long bizId;

    /**
     * 是否已读
     */
    private Boolean isRead;

    /**
     * 创建时间
     */
    private Date createdTime;

}
