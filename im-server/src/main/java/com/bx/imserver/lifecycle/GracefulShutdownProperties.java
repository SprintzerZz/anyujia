package com.bx.imserver.lifecycle;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 优雅下线参数。总耗时约为 unreadyWaitMs + awaitMs + 强制断开耗时 + Kafka 消费者/投递线程停止耗时,
 * 必须小于 K8s 的 terminationGracePeriodSeconds 减去 preStop 的等待时间。
 */
@Data
@Component
@ConfigurationProperties(prefix = "im.shutdown")
public class GracefulShutdownProperties {

    /**
     * 收到停机信号后先只把就绪探针置为失败、继续正常服务的时长,让负载均衡摘掉本节点。
     * K8s 下由 preStop 负责这段等待,保持 0 即可;非 K8s 环境(nginx 主动健康检查)可按检查周期设置
     */
    private long unreadyWaitMs = 0;

    /**
     * 通知客户端后,客户端随机打散重连的时间窗口
     */
    private long reconnectWindowMs = 10000;

    /**
     * 等待客户端自行断开的最长时间,应大于 reconnectWindowMs
     */
    private long awaitMs = 15000;

    /**
     * 强制断开剩余连接时每批的数量
     */
    private int closeBatchSize = 500;

    /**
     * 强制断开时两批之间的间隔
     */
    private long closeBatchIntervalMs = 100;
}
