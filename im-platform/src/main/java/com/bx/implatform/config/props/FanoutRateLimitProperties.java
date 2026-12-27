package com.bx.implatform.config.props;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * P3-09 基于消息扇出成本与网关/存储负载的动态令牌桶限流配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.rate-limit.fanout")
public class FanoutRateLimitProperties {

    /** 是否启用扇出成本令牌桶限流（单变量压测与灰度开关） */
    private boolean enabled = false;

    /** 全局每秒允许的扇出令牌数（所有平台实例共享） */
    private long globalTokensPerSec = 400_000L;

    /** 全局突发桶容量 */
    private long globalBurstTokens = 600_000L;

    /** 单群每秒允许的扇出令牌数（防止单热群耗尽全局预算） */
    private long groupTokensPerSec = 150_000L;

    /** 单群突发桶容量 */
    private long groupBurstTokens = 250_000L;

    /** 单网关节点每秒允许的扇出令牌数（双平台实例共享，受网关过载状态机系数动态缩放） */
    private long nodeTokensPerSec = 250_000L;

    /** 单网关节点突发桶容量 */
    private long nodeBurstTokens = 350_000L;

    /** 基准消息正文长度（字节），小于等于该值权重为 1.0 */
    private int baseMessageBytes = 512;

    /** 大消息最大权重倍数 */
    private double maxSizeWeight = 4.0;

    /** 暂存最老待刷库消息年龄超过该值（ms）时触发存储压力降速（0.5x） */
    private long storageOldestPendingWarnMs = 3_000L;

    /** 暂存最老待刷库消息年龄超过该值（ms）时拒绝新消息，优先排空存量 */
    private long storageOldestPendingStopMs = 10_000L;

    /** 连续刷库失败达到该次数时拒绝新消息，优先恢复存储 */
    private int storageMaxConsecutiveFlushFailures = 3;

    /** 网关负载因子本地缓存时长（ms） */
    private long loadCacheTtlMs = 500L;
}
