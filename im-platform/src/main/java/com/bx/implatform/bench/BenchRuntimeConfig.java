package com.bx.implatform.bench;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 压测与故障注入运行态配置（全部默认关闭，仅当 im.bench.fault.enabled=true 时启用）。
 * 生产环境默认走单次 volatile false 快速路径，零额外开销。
 */
@Slf4j
@Component
public class BenchRuntimeConfig {

    public static volatile boolean FAULT_ENABLED = false;
    public static volatile boolean GROUP_LEGACY_LOCK = false;

    // 场景1：发号后、发 Kafka 前的随机延迟注入
    public static volatile double sendDelayRatio = 0.0;
    public static volatile int sendDelayMaxMs = 0;
    // P4 故障注入：Kafka Broker 确认后、待投递任务清理前的可控停顿（供外部 kill -9 验证故障 ②）
    public static volatile int holdBeforeDeliveryCleanupMs = 0;

    // 场景5：异步落库一致性与可控同步点
    public static volatile boolean holdBatchFlush = false;
    public static volatile int holdFlushBeforeInsertMs = 0;
    public static volatile int holdFlushBeforeAckMs = 0;
    public static volatile boolean failSyncFlush = false;
    public static volatile boolean failSyncRedis = false;

    // 场景7：补拉失败注入（0=关闭, 500, 429, 504）
    public static volatile int syncInjectErrorCode = 0;
    public static volatile int syncInjectDelayMs = 0;
    public static final AtomicInteger syncInjectRemaining = new AtomicInteger(0);

    // 专项一/二精确服务端埋点计数器
    public static final AtomicLong syncRequestsTotal = new AtomicLong(0);
    public static final AtomicLong syncRequestsAccepted = new AtomicLong(0);
    public static final AtomicLong syncRequestsRateLimited = new AtomicLong(0);
    public static final AtomicLong syncFlushPendingCalls = new AtomicLong(0);
    public static final AtomicLong syncDbQueries = new AtomicLong(0);
    public static final AtomicLong tailCheckCalls = new AtomicLong(0);
    public static final AtomicLong groupBatchFlushes = new AtomicLong(0);
    public static final AtomicLong groupBatchRows = new AtomicLong(0);
    public static final AtomicLong privateBatchFlushes = new AtomicLong(0);
    public static final AtomicLong privateBatchRows = new AtomicLong(0);

    // 10ms 粒度补拉请求直方图（key = epochMs / 10）
    public static final ConcurrentHashMap<Long, AtomicLong> sync10msBuckets = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<Long, AtomicLong> syncRateLimited10msBuckets = new ConcurrentHashMap<>();

    @Value("${im.bench.fault.enabled:false}")
    private boolean faultEnabledProp;

    @Value("${im.bench.group-legacy-lock:false}")
    private boolean groupLegacyLockProp;

    @PostConstruct
    public void init() {
        FAULT_ENABLED = faultEnabledProp;
        GROUP_LEGACY_LOCK = groupLegacyLockProp;
        if (FAULT_ENABLED || GROUP_LEGACY_LOCK) {
            log.warn("压测运行态开关已激活: faultEnabled={}, groupLegacyLock={}", FAULT_ENABLED, GROUP_LEGACY_LOCK);
        }
    }

    public static void maybeDelayBeforeKafka() {
        if (!FAULT_ENABLED) {
            return;
        }
        int maxMs = sendDelayMaxMs;
        double ratio = sendDelayRatio;
        if (maxMs <= 0 || ratio <= 0.0) {
            return;
        }
        if (ratio >= 1.0 || ThreadLocalRandom.current().nextDouble() < ratio) {
            int sleepMs = ThreadLocalRandom.current().nextInt(1, maxMs + 1);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static void maybeDelayBeforeDeliveryCleanup() {
        if (!FAULT_ENABLED || holdBeforeDeliveryCleanupMs <= 0) {
            return;
        }
        try {
            Thread.sleep(holdBeforeDeliveryCleanupMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void recordSyncArrival() {
        if (!FAULT_ENABLED) return;
        syncRequestsTotal.incrementAndGet();
        long bucket = System.currentTimeMillis() / 10;
        if (sync10msBuckets.size() < 20000) {
            sync10msBuckets.computeIfAbsent(bucket, k -> new AtomicLong(0)).incrementAndGet();
        }
    }

    public static void recordSyncRateLimited() {
        if (!FAULT_ENABLED) return;
        syncRequestsRateLimited.incrementAndGet();
        long bucket = System.currentTimeMillis() / 10;
        if (syncRateLimited10msBuckets.size() < 20000) {
            syncRateLimited10msBuckets.computeIfAbsent(bucket, k -> new AtomicLong(0)).incrementAndGet();
        }
    }

    public static void recordSyncAccepted() {
        if (!FAULT_ENABLED) return;
        syncRequestsAccepted.incrementAndGet();
    }

    public static void recordSyncFlushPending() {
        if (!FAULT_ENABLED) return;
        syncFlushPendingCalls.incrementAndGet();
    }

    public static void recordSyncDbQuery() {
        if (!FAULT_ENABLED) return;
        syncDbQueries.incrementAndGet();
    }

    public static void recordTailCheck() {
        if (!FAULT_ENABLED) return;
        tailCheckCalls.incrementAndGet();
    }

    public static void recordGroupBatch(int rows) {
        if (!FAULT_ENABLED) return;
        groupBatchFlushes.incrementAndGet();
        groupBatchRows.addAndGet(rows);
    }

    public static void recordPrivateBatch(int rows) {
        if (!FAULT_ENABLED) return;
        privateBatchFlushes.incrementAndGet();
        privateBatchRows.addAndGet(rows);
    }

    public static void resetFaults() {
        sendDelayRatio = 0.0;
        sendDelayMaxMs = 0;
        holdBeforeDeliveryCleanupMs = 0;
        holdBatchFlush = false;
        holdFlushBeforeInsertMs = 0;
        holdFlushBeforeAckMs = 0;
        failSyncFlush = false;
        failSyncRedis = false;
        syncInjectErrorCode = 0;
        syncInjectDelayMs = 0;
        syncInjectRemaining.set(0);
    }

    public static void resetMetrics() {
        syncRequestsTotal.set(0);
        syncRequestsAccepted.set(0);
        syncRequestsRateLimited.set(0);
        syncFlushPendingCalls.set(0);
        syncDbQueries.set(0);
        tailCheckCalls.set(0);
        groupBatchFlushes.set(0);
        groupBatchRows.set(0);
        privateBatchFlushes.set(0);
        privateBatchRows.set(0);
        sync10msBuckets.clear();
        syncRateLimited10msBuckets.clear();
    }

    public static Map<String, Object> snapshotMetrics(boolean includeBuckets) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("faultEnabled", FAULT_ENABLED);
        m.put("groupLegacyLock", GROUP_LEGACY_LOCK);
        m.put("sendDelayRatio", sendDelayRatio);
        m.put("sendDelayMaxMs", sendDelayMaxMs);
        m.put("holdBatchFlush", holdBatchFlush);
        m.put("failSyncFlush", failSyncFlush);
        m.put("failSyncRedis", failSyncRedis);
        m.put("syncInjectErrorCode", syncInjectErrorCode);
        m.put("syncInjectRemaining", syncInjectRemaining.get());
        m.put("syncRequestsTotal", syncRequestsTotal.get());
        m.put("syncRequestsAccepted", syncRequestsAccepted.get());
        m.put("syncRequestsRateLimited", syncRequestsRateLimited.get());
        m.put("syncFlushPendingCalls", syncFlushPendingCalls.get());
        m.put("syncDbQueries", syncDbQueries.get());
        m.put("tailCheckCalls", tailCheckCalls.get());
        long gFlushes = groupBatchFlushes.get();
        long gRows = groupBatchRows.get();
        m.put("groupBatchFlushes", gFlushes);
        m.put("groupBatchRows", gRows);
        m.put("groupBatchAvgSize", gFlushes > 0 ? (double) gRows / gFlushes : 0.0);
        long pFlushes = privateBatchFlushes.get();
        long pRows = privateBatchRows.get();
        m.put("privateBatchFlushes", pFlushes);
        m.put("privateBatchRows", pRows);
        m.put("privateBatchAvgSize", pFlushes > 0 ? (double) pRows / pFlushes : 0.0);
        if (includeBuckets) {
            TreeMap<Long, Long> b10 = new TreeMap<>();
            sync10msBuckets.forEach((k, v) -> b10.put(k, v.get()));
            TreeMap<Long, Long> rl10 = new TreeMap<>();
            syncRateLimited10msBuckets.forEach((k, v) -> rl10.put(k, v.get()));
            m.put("sync10msBuckets", b10);
            m.put("syncRateLimited10msBuckets", rl10);
        }
        return m;
    }
}
