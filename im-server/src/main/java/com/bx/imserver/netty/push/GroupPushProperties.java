package com.bx.imserver.netty.push;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * P3-04 ~ P3-07 群消息推送链路配置开关（支持单变量 A/B 对照压测与灰度切换）。
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.push")
public class GroupPushProperties {

    /**
     * P3-05 结果回传模式：默认 ALL 兼容旧链路，验证后可切换为 FAILURE_ONLY 或 NONE。
     */
    private PushResultMode resultMode = PushResultMode.ALL;

    /**
     * P3-06 是否开启按 EventLoop 分组 + 有界 FIFO 分段批量写入。
     */
    private boolean eventLoopBatchEnabled = true;

    /**
     * P3-06 单次 EventLoop 调度最多写入的接收终端数，避免长群循环饿死读事件与心跳。
     */
    private int eventLoopChunkSize = 64;

    /**
     * P3-06 单个 EventLoop 待写队列允许排队的最大终端帧数上限（拒绝无界缓存）。
     */
    private int maxPendingTargetsPerLoop = 65536;

    /**
     * P3-06 单个 EventLoop 待写队列允许排队的最大字节估算上限。
     */
    private long maxPendingBytesPerLoop = 64L * 1024 * 1024;

    /**
     * P3-07 是否开启同 Channel 连续 write 合并 flush。
     */
    private boolean flushCoalesceEnabled = true;

    /**
     * P3-07 同 Channel 累计达到多少帧时立即触发 flush。
     */
    private int flushCoalesceMaxFrames = 16;

    /**
     * P3-07 低流量尾帧兜底定时 flush 间隔（毫秒）。
     */
    private long flushCoalesceDelayMs = 1L;

    /**
     * P3-04 断连及推送异常聚合日志汇总输出周期（秒）。
     */
    private long failureLogSummaryIntervalSeconds = 10L;

    // ---------- P3-08 Netty 写水位、慢连接背压与网关过载状态机 ----------

    /** Netty 写缓冲区低水位（字节），默认 32KB */
    private int writeBufferLowWaterMark = 32 * 1024;

    /** Netty 写缓冲区高水位（字节），默认 128KB */
    private int writeBufferHighWaterMark = 128 * 1024;

    /** 是否开启单连接背压与慢连接分级隔离 */
    private boolean backpressureEnabled = true;

    /** 单连接有界待写缓冲最大帧数 */
    private int maxChannelBufferFrames = 64;

    /** 单连接有界待写缓冲最大字节数（默认 256KB） */
    private long maxChannelBufferBytes = 256L * 1024;

    /** 单连接有界缓冲中队头帧允许等待的最长时间（毫秒） */
    private long maxChannelBufferWaitMs = 1000L;

    /** 网关全局慢连接待写缓冲最大字节数（默认 64MB） */
    private long maxGlobalBufferBytes = 64L * 1024 * 1024;

    /** 持续不可写达到该时长后进入中度/重度降级补拉阶段（毫秒） */
    private long slowDegradeAfterMs = 1000L;

    /** 持续不可写超过该时长判定为异常慢连接并主动断开（毫秒） */
    private long slowCloseAfterMs = 10_000L;

    /** 可恢复普通群消息在重度积压时是否允许降级为补拉 + 尾序号核对提示 */
    private boolean allowDegradeToSync = true;

    /** 网关过载状态机采样与向 Redis 汇报负载的周期（毫秒） */
    private long overloadSampleIntervalMs = 1000L;

    /** 连续多少个采样窗口达标后进入 BUSY / OVERLOAD 状态 */
    private int overloadTriggerWindows = 3;

    /** 负载回落后进入并完成 RECOVERING 的冷却窗口数（默认 30 个 1s 窗口 = 30s） */
    private int overloadRecoverCooldownWindows = 30;
}
