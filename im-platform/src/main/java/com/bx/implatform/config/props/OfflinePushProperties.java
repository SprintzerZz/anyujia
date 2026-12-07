package com.bx.implatform.config.props;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 离线推送配置（uni-push 2.0，通过 URL 化的 uniCloud 云函数下发）
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.push")
public class OfflinePushProperties {

    private boolean enabled = false;

    /**
     * 云函数 URL 化后的地址
     */
    private String url;

    /**
     * 与云函数共享的签名密钥，签名为 HMAC-SHA256(secret, timestamp + "\n" + body) 的十六进制
     */
    private String secret;

    private int timeoutMs = 3000;

    /**
     * 通知栏是否展示消息正文，关闭时只提示"收到一条新消息"
     */
    private boolean showContent = true;

    /**
     * 同一用户同一会话在该时间内只推送一次，避免连续消息刷屏
     */
    private int throttleSeconds = 5;

    /**
     * 每个用户保留的推送设备数
     */
    private int maxDevicesPerUser = 5;

}
