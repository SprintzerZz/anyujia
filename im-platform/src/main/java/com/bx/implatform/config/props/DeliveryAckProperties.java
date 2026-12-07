package com.bx.implatform.config.props;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 私聊消息客户端送达回执配置
 * 开启后消息的"已送达"以客户端回执为准；未在超时时间内回执的消息按终端补推，超过补推次数后走离线推送兜底
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.message.delivery-ack")
public class DeliveryAckProperties {

    /**
     * 关闭时沿用服务端写入 channel 成功即视为送达的旧逻辑（兼容未升级的客户端）
     */
    private boolean enabled = true;

    /**
     * 等待回执的超时时间
     */
    private int timeoutSeconds = 15;

    /**
     * 单个终端最多补推次数
     */
    private int maxRetries = 2;

}
