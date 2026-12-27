package com.bx.imserver.netty.push;

import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.IMChannelGroup;
import com.bx.imserver.netty.IMServerGroup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P3-08 网关动态过载保护状态机（NORMAL / BUSY / OVERLOAD / CRITICAL / RECOVERING）：
 * <ul>
 *     <li>队列硬上限（>=95%）或全局背压缓冲 >=95% 立即进入 CRITICAL，无需等待窗口；</li>
 *     <li>队列 >=80% 或最老排队等待 >200ms 持续 3 个 1s 窗口进入 OVERLOAD；</li>
 *     <li>队列 >=60% 或不可写连接占比 >=5% 持续 3 个 1s 窗口进入 BUSY；</li>
 *     <li>队列 <50%、等待 <50ms 且不增长持续 30s 后进入 RECOVERING 分步放开预算，复发立即回退保护态；</li>
 *     <li>定期将本节点状态与预算系数写入 Redis（{@code im:server:load:{serverId}}），供双平台实例共享感知。</li>
 * </ul>
 */
@Slf4j
@Component
public class GatewayOverloadController {

    public static final String REDIS_SERVER_LOAD_PREFIX = "im:server:load:";

    public enum OverloadState {
        NORMAL(0, 1.0),
        BUSY(1, 0.65),
        OVERLOAD(2, 0.35),
        CRITICAL(3, 0.10),
        RECOVERING(4, 0.50);

        private final int code;
        private final double defaultBudgetFactor;

        OverloadState(int code, double defaultBudgetFactor) {
            this.code = code;
            this.defaultBudgetFactor = defaultBudgetFactor;
        }

        public int code() {
            return code;
        }

        public double defaultBudgetFactor() {
            return defaultBudgetFactor;
        }
    }

    public record LoadMetrics(double queueOccupancyRatio,
                              long oldestQueueWaitMs,
                              double globalBufferRatio,
                              double unwritableChannelRatio) {
    }

    private final GroupPushProperties properties;
    private final GroupPushDispatcher pushDispatcher;
    private final SlowChannelBackpressureManager backpressureManager;
    private final RedisMQTemplate redisMQTemplate;
    private final ServerPrometheusMetrics metrics;

    private final AtomicReference<OverloadState> state = new AtomicReference<>(OverloadState.NORMAL);
    private volatile double budgetFactor = 1.0;
    private int busyStreak;
    private int overloadStreak;
    private int healthyStreak;
    private double prevQueueRatio;
    private ScheduledExecutorService scheduler;

    @Autowired
    public GatewayOverloadController(GroupPushProperties properties,
                                     GroupPushDispatcher pushDispatcher,
                                     SlowChannelBackpressureManager backpressureManager,
                                     ObjectProvider<RedisMQTemplate> redisProvider,
                                     ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(properties, pushDispatcher, backpressureManager,
                redisProvider == null ? null : redisProvider.getIfAvailable(),
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public GatewayOverloadController(GroupPushProperties properties,
                                     GroupPushDispatcher pushDispatcher,
                                     SlowChannelBackpressureManager backpressureManager,
                                     RedisMQTemplate redisMQTemplate,
                                     ServerPrometheusMetrics metrics) {
        this.properties = properties == null ? new GroupPushProperties() : properties;
        this.pushDispatcher = pushDispatcher;
        this.backpressureManager = backpressureManager;
        this.redisMQTemplate = redisMQTemplate;
        this.metrics = metrics;
        if (this.metrics != null) {
            this.metrics.registerPushQueueGauge(
                    "im.server.overload.state",
                    "Gateway overload state machine code (0=NORMAL,1=BUSY,2=OVERLOAD,3=CRITICAL,4=RECOVERING)",
                    this,
                    ctrl -> ctrl.getState().code());
            this.metrics.registerPushQueueGauge(
                    "im.server.overload.budget.factor",
                    "Dynamic send budget factor published by this im-server (0.1..1.0)",
                    this,
                    GatewayOverloadController::getBudgetFactor);
        }
    }

    @PostConstruct
    public void start() {
        long intervalMs = Math.max(200L, properties.getOverloadSampleIntervalMs());
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "im-gateway-overload-controller");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::sampleAndPublish, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    public OverloadState getState() {
        return state.get();
    }

    public double getBudgetFactor() {
        return budgetFactor;
    }

    public void sampleAndPublish() {
        try {
            LoadMetrics lm = collectCurrentMetrics();
            OverloadState updated = evaluate(lm);
            publishLoadToRedis(updated, lm);
        } catch (Exception e) {
            log.debug("网关负载采样汇报异常", e);
        }
    }

    public LoadMetrics collectCurrentMetrics() {
        double qRatio = pushDispatcher != null ? pushDispatcher.getMaxLoopOccupancyRatio() : 0.0;
        long oldestWaitMs = pushDispatcher != null ? pushDispatcher.getOldestQueueWaitMs() : 0L;
        double bufRatio = backpressureManager != null && properties.getMaxGlobalBufferBytes() > 0
                ? Math.min(1.0, (double) backpressureManager.getGlobalBufferedBytes() / properties.getMaxGlobalBufferBytes())
                : 0.0;
        int totalCh = IMChannelGroup.size();
        int unwritable = backpressureManager != null ? backpressureManager.getUnwritableChannelCount() : 0;
        double unwritableRatio = totalCh > 0 ? Math.min(1.0, (double) unwritable / totalCh) : 0.0;
        return new LoadMetrics(qRatio, oldestWaitMs, bufRatio, unwritableRatio);
    }

    /**
     * 执行单次 1s 窗口状态评估，返回评估后的状态（纯同步确定性方法，便于单测验证全状态跃迁）。
     */
    public synchronized OverloadState evaluate(LoadMetrics lm) {
        int triggerWindows = Math.max(1, properties.getOverloadTriggerWindows());
        int recoverCooldown = Math.max(1, properties.getOverloadRecoverCooldownWindows());
        OverloadState current = state.get();

        // 1. 硬上限：立即进入 CRITICAL，无需等待窗口
        if (lm.queueOccupancyRatio() >= 0.95 || lm.globalBufferRatio() >= 0.95) {
            busyStreak = triggerWindows;
            overloadStreak = triggerWindows;
            healthyStreak = 0;
            prevQueueRatio = lm.queueOccupancyRatio();
            transitionTo(OverloadState.CRITICAL, OverloadState.CRITICAL.defaultBudgetFactor());
            return OverloadState.CRITICAL;
        }

        // 2. OVERLOAD 条件：队列 >=80% 或最老等待 >200ms
        boolean isOverload = lm.queueOccupancyRatio() >= 0.80 || lm.oldestQueueWaitMs() > 200L;
        // 3. BUSY 条件：队列 >=60% 或不可写连接占比 >=5%
        boolean isBusy = isOverload || lm.queueOccupancyRatio() >= 0.60 || lm.unwritableChannelRatio() >= 0.05;
        // 4. 健康恢复条件：队列 <50%、等待 <50ms 且积压不增长
        boolean isHealthy = lm.queueOccupancyRatio() < 0.50
                && lm.oldestQueueWaitMs() < 50L
                && lm.globalBufferRatio() < 0.50
                && lm.unwritableChannelRatio() < 0.03
                && lm.queueOccupancyRatio() <= prevQueueRatio + 0.02;
        prevQueueRatio = lm.queueOccupancyRatio();

        if (isOverload) {
            overloadStreak++;
            busyStreak++;
            healthyStreak = 0;
            // 若在恢复阶段复发，立即退回 OVERLOAD
            if (current == OverloadState.RECOVERING || overloadStreak >= triggerWindows) {
                transitionTo(OverloadState.OVERLOAD, OverloadState.OVERLOAD.defaultBudgetFactor());
                return OverloadState.OVERLOAD;
            }
        } else if (isBusy) {
            overloadStreak = 0;
            busyStreak++;
            healthyStreak = 0;
            if (current == OverloadState.RECOVERING) {
                transitionTo(OverloadState.BUSY, OverloadState.BUSY.defaultBudgetFactor());
                return OverloadState.BUSY;
            }
            if (current == OverloadState.NORMAL && busyStreak >= triggerWindows) {
                transitionTo(OverloadState.BUSY, OverloadState.BUSY.defaultBudgetFactor());
                return OverloadState.BUSY;
            }
        } else if (isHealthy) {
            overloadStreak = 0;
            busyStreak = 0;
            if (current != OverloadState.NORMAL) {
                healthyStreak++;
                if (current != OverloadState.RECOVERING && healthyStreak >= recoverCooldown) {
                    healthyStreak = 0;
                    double nextFactor = Math.min(1.0, Math.max(budgetFactor, OverloadState.OVERLOAD.defaultBudgetFactor()) + 0.15);
                    transitionTo(OverloadState.RECOVERING, nextFactor);
                } else if (current == OverloadState.RECOVERING && healthyStreak >= Math.max(1, recoverCooldown / 3)) {
                    healthyStreak = 0;
                    double nextFactor = Math.min(1.0, budgetFactor + 0.15);
                    if (nextFactor >= 0.999) {
                        transitionTo(OverloadState.NORMAL, 1.0);
                    } else {
                        budgetFactor = nextFactor;
                    }
                }
            }
        } else {
            // 中间灰色区间（50%~60%），不重置当前状态，只暂停健康累计
            healthyStreak = 0;
            overloadStreak = 0;
        }
        return state.get();
    }

    private void transitionTo(OverloadState next, double nextFactor) {
        OverloadState prev = state.getAndSet(next);
        budgetFactor = nextFactor;
        if (prev != next) {
            log.warn("网关过载状态切换: {} -> {}, budgetFactor={}", prev, next, String.format("%.2f", nextFactor));
        }
    }

    private void publishLoadToRedis(OverloadState current, LoadMetrics lm) {
        if (redisMQTemplate == null || IMServerGroup.serverId == null) {
            return;
        }
        String key = REDIS_SERVER_LOAD_PREFIX + IMServerGroup.serverId;
        String value = current.name() + "|"
                + String.format("%.2f", budgetFactor) + "|"
                + String.format("%.3f", lm.queueOccupancyRatio()) + "|"
                + lm.oldestQueueWaitMs() + "|"
                + System.currentTimeMillis();
        redisMQTemplate.opsForValue().set(key, value, 5, TimeUnit.SECONDS);
    }
}
