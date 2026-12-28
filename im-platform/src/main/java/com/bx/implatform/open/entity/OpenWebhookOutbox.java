package com.bx.implatform.open.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("open_webhook_outbox")
public class OpenWebhookOutbox {

    public static final int STATUS_PENDING = 0;
    public static final int STATUS_SENT = 1;
    public static final int STATUS_DEAD = 2;
    public static final int STATUS_PROCESSING = 3;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String eventId;

    private String clientId;

    private String convKey;

    private Long userId;

    private String eventType;

    private String payloadJson;

    /** 0 pending, 1 sent, 2 failed dead-letter, 3 processing (claimed) */
    private Integer status;

    private Integer retryCount;

    private Date nextRetryAt;

    private String claimToken;

    private Date leaseUntil;

    private String lastError;

    private Date createdTime;

    private Date updatedTime;
}
