package com.bx.imcommon.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 服务端即将下线时推送给客户端的重连通知
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class IMReconnectInfo {

    /**
     * 客户端在 [0, maxDelayMs) 内随机延迟后主动断开并重连,把重连压力打散到这个时间窗口内
     */
    private Long maxDelayMs;
}
