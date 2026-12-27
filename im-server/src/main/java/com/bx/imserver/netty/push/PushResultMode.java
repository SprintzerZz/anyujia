package com.bx.imserver.netty.push;

/**
 * P3-05 群消息推送结果回传模式。
 */
public enum PushResultMode {
    /** 兼容旧行为：回传成功与失败的全部终端结果 */
    ALL,
    /** 仅回传失败/离线明细（保留 App 离线推送与失败处理），成功仅在网关本地计数 */
    FAILURE_ONLY,
    /** 不向 Kafka 回传任何群消息结果，仅保留网关本地指标 */
    NONE
}
