package com.bx.implatform.open.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Data
@ConfigurationProperties(prefix = "open-platform")
public class OpenPlatformProperties {

    private boolean enabled = false;

    private long codeTtlSeconds = 300;

    private long accessTokenTtlSeconds = 7200;

    private long refreshTokenTtlSeconds = 2592000;

    private int webhookTimeoutMs = 5000;

    private int webhookMaxRetries = 3;

    private int webhookLeaseSeconds = 60;

    private int webhookPoolSize = 4;

    private int webhookQueueCapacity = 200;
}
