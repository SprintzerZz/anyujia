package com.bx.implatform.util;

import com.bx.implatform.config.props.FanoutRateLimitProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.impl.GroupMessageBatchStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P3-09 基于在线扇出成本 × 消息大小权重的 Redis 分布式多维令牌桶限流器：
 * <ul>
 *     <li>多 {@code im-platform} 实例共享全局、单群与单网关节点预算，使用 Redis {@code TIME} 统一时钟；</li>
 *     <li>一次 Lua 脚本原子校验全部维度（全局、群级、目标节点级），全部满足才扣减，任一不足则返回建议重试时间且不扣减其它维度；</li>
 *     <li>联动 P3-08 网关负载快照（{@code im:server:load:{serverId}}）与 P3-10 暂存刷库健康度，动态缩放发送预算；</li>
 *     <li>严格在分配 {@code seqNo} 之前执行，拒绝请求不产生无效序号缺口。</li>
 * </ul>
 */
@Slf4j
@Component
public class FanoutRateLimiter {

    /**
     * KEYS: [bucketKey1, bucketKey2, ...]
     * ARGV: [rate1, cap1, cost1, rate2, cap2, cost2, ...]
     * 返回: {allowed(1/0), retryAfterMs, deniedIndex(1-based or 0)}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> MULTI_TOKEN_BUCKET = new DefaultRedisScript<>(
            "if redis.replicate_commands then redis.replicate_commands() end; " +
                    "local t = redis.call('TIME'); " +
                    "local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000); " +
                    "local n = #KEYS; " +
                    "local updated = {}; " +
                    "for i = 1, n do " +
                    "  local rate = tonumber(ARGV[(i - 1) * 3 + 1]); " +
                    "  local cap = tonumber(ARGV[(i - 1) * 3 + 2]); " +
                    "  local cost = tonumber(ARGV[(i - 1) * 3 + 3]); " +
                    "  if cost > cap then cost = cap end; " +
                    "  local data = redis.call('HMGET', KEYS[i], 'tokens', 'ts'); " +
                    "  local tokens = tonumber(data[1]); " +
                    "  local ts = tonumber(data[2]); " +
                    "  if not tokens or not ts then tokens = cap; ts = now; end; " +
                    "  local elapsed = math.max(0, now - ts); " +
                    "  tokens = math.min(cap, tokens + (elapsed * rate / 1000.0)); " +
                    "  if tokens < cost then " +
                    "    local deficit = cost - tokens; " +
                    "    local retryMs = math.max(50, math.ceil(deficit * 1000.0 / math.max(1, rate))); " +
                    "    return {0, retryMs, i}; " +
                    "  end; " +
                    "  updated[i] = tokens - cost; " +
                    "end; " +
                    "for i = 1, n do " +
                    "  redis.call('HMSET', KEYS[i], 'tokens', string.format('%.3f', updated[i]), 'ts', now); " +
                    "  redis.call('EXPIRE', KEYS[i], 60); " +
                    "end; " +
                    "return {1, 0, 0}", List.class);

    public record AcquireResult(boolean allowed, long retryAfterMs, String deniedDimension, long totalCost) {
        public static AcquireResult pass(long cost) {
            return new AcquireResult(true, 0L, null, cost);
        }
    }

    private record CachedLoad(double budgetFactor, long fetchedAtMs) {
    }

    private final StringRedisTemplate redis;
    private final FanoutRateLimitProperties properties;
    private final GroupMessageBatchStore batchStore;
    private final MessageObservabilityMetrics observabilityMetrics;
    private final ConcurrentHashMap<Integer, CachedLoad> nodeLoadCache = new ConcurrentHashMap<>();

    @Autowired
    public FanoutRateLimiter(StringRedisTemplate redis,
                             FanoutRateLimitProperties properties,
                             ObjectProvider<GroupMessageBatchStore> batchStoreProvider,
                             ObjectProvider<MessageObservabilityMetrics> metricsProvider) {
        this(redis, properties,
                batchStoreProvider == null ? null : batchStoreProvider.getIfAvailable(),
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public FanoutRateLimiter(StringRedisTemplate redis,
                             FanoutRateLimitProperties properties,
                             GroupMessageBatchStore batchStore,
                             MessageObservabilityMetrics observabilityMetrics) {
        this.redis = redis;
        this.properties = properties == null ? new FanoutRateLimitProperties() : properties;
        this.batchStore = batchStore;
        this.observabilityMetrics = observabilityMetrics;
    }

    public double computeSizeWeight(int contentBytes) {
        int base = Math.max(64, properties.getBaseMessageBytes());
        if (contentBytes <= base) {
            return 1.0;
        }
        double raw = 1.0 + (contentBytes - base) / 1024.0;
        return Math.min(Math.max(1.0, properties.getMaxSizeWeight()), raw);
    }

    public long computeCost(int onlineReceivers, int contentBytes) {
        int fanout = Math.max(1, onlineReceivers);
        return Math.max(1L, (long) Math.ceil(fanout * computeSizeWeight(contentBytes)));
    }

    /**
     * 校验群消息发送预算：支持传入估算的总在线数和各目标节点分布（无节点分布时按全局 + 单群维度限流）。
     */
    public AcquireResult tryAcquireGroupFanout(Long groupId,
                                               int estimatedOnlineReceivers,
                                               int contentBytes,
                                               Map<Integer, Integer> perNodeOnlineCounts) {
        if (!properties.isEnabled()) {
            return AcquireResult.pass(0L);
        }
        // 1. 存储层压力保护（刷库连续失败或暂存最老年龄超硬阈值时拒绝新消息，优先排空存量）
        double storageScale = 1.0;
        if (batchStore != null) {
            if (batchStore.getConsecutiveFlushFailures() >= Math.max(1, properties.getStorageMaxConsecutiveFlushFailures())) {
                return new AcquireResult(false, 1000L, "storage_flush_fail", 0L);
            }
            long oldestAgeMs = batchStore.getOldestPendingAgeMs();
            if (oldestAgeMs >= Math.max(1000L, properties.getStorageOldestPendingStopMs())) {
                return new AcquireResult(false, 1000L, "storage_lag", 0L);
            }
            if (oldestAgeMs >= Math.max(500L, properties.getStorageOldestPendingWarnMs())) {
                storageScale = 0.5;
            }
        }

        double sizeWeight = computeSizeWeight(contentBytes);
        long totalCost = computeCost(estimatedOnlineReceivers, contentBytes);

        // 2. 组装多维令牌桶参数（全局 + 群级 + 各目标网关节点）
        List<String> keys = new ArrayList<>();
        List<String> dimensions = new ArrayList<>();
        List<String> args = new ArrayList<>();

        double minNodeFactor = 1.0;
        Map<Integer, Integer> nodeMap = perNodeOnlineCounts == null ? Collections.emptyMap() : perNodeOnlineCounts;
        if (!nodeMap.isEmpty()) {
            for (Integer serverId : nodeMap.keySet()) {
                minNodeFactor = Math.min(minNodeFactor, readNodeBudgetFactor(serverId));
            }
        }
        double globalScale = Math.max(0.1, Math.min(storageScale, minNodeFactor));

        // 维度 1：全局预算
        long effGlobalRate = Math.max(1L, Math.round(properties.getGlobalTokensPerSec() * globalScale));
        long effGlobalCap = Math.max(effGlobalRate, Math.round(properties.getGlobalBurstTokens() * globalScale));
        keys.add(RedisKey.IM_FANOUT_RATE_LIMIT + ":global");
        dimensions.add("global");
        args.add(Long.toString(effGlobalRate));
        args.add(Long.toString(effGlobalCap));
        args.add(Long.toString(totalCost));

        // 维度 2：单群预算（防止单热群打满整机）
        long effGroupRate = Math.max(1L, Math.round(properties.getGroupTokensPerSec() * globalScale));
        long effGroupCap = Math.max(effGroupRate, Math.round(properties.getGroupBurstTokens() * globalScale));
        keys.add(RedisKey.IM_FANOUT_RATE_LIMIT + ":group:" + groupId);
        dimensions.add("group");
        args.add(Long.toString(effGroupRate));
        args.add(Long.toString(effGroupCap));
        args.add(Long.toString(totalCost));

        // 维度 3：目标节点共享预算（双平台实例共享同一节点令牌桶）
        for (Map.Entry<Integer, Integer> entry : nodeMap.entrySet()) {
            Integer serverId = entry.getKey();
            int nodeReceivers = entry.getValue() == null ? 0 : entry.getValue();
            if (serverId == null || nodeReceivers <= 0) {
                continue;
            }
            double nodeScale = Math.max(0.1, Math.min(storageScale, readNodeBudgetFactor(serverId)));
            long effNodeRate = Math.max(1L, Math.round(properties.getNodeTokensPerSec() * nodeScale));
            long effNodeCap = Math.max(effNodeRate, Math.round(properties.getNodeBurstTokens() * nodeScale));
            long nodeCost = Math.max(1L, (long) Math.ceil(nodeReceivers * sizeWeight));
            keys.add(RedisKey.IM_FANOUT_RATE_LIMIT + ":node:" + serverId);
            dimensions.add("node");
            args.add(Long.toString(effNodeRate));
            args.add(Long.toString(effNodeCap));
            args.add(Long.toString(nodeCost));
        }

        try {
            List<?> res = redis.execute(MULTI_TOKEN_BUCKET, keys, args.toArray());
            if (res == null || res.isEmpty()) {
                return AcquireResult.pass(totalCost);
            }
            long allowed = ((Number) res.get(0)).longValue();
            if (allowed == 1L) {
                return AcquireResult.pass(totalCost);
            }
            long retryMs = res.size() > 1 ? ((Number) res.get(1)).longValue() : 200L;
            int deniedIdx = res.size() > 2 ? ((Number) res.get(2)).intValue() : 1;
            String dim = (deniedIdx >= 1 && deniedIdx <= dimensions.size())
                    ? dimensions.get(deniedIdx - 1) : "global";
            return new AcquireResult(false, Math.max(50L, retryMs), dim, totalCost);
        } catch (Exception e) {
            log.warn("扇出令牌桶限流检查异常，降级放行, groupId:{}", groupId, e);
            return AcquireResult.pass(totalCost);
        }
    }

    public void checkGroupFanout(Long groupId,
                                 int estimatedOnlineReceivers,
                                 int contentBytes,
                                 Map<Integer, Integer> perNodeOnlineCounts) {
        AcquireResult result = tryAcquireGroupFanout(groupId, estimatedOnlineReceivers, contentBytes, perNodeOnlineCounts);
        if (!result.allowed()) {
            String dim = result.deniedDimension() == null ? "unknown" : result.deniedDimension();
            if (observabilityMetrics != null) {
                observabilityMetrics.recordFanoutRateLimitRejected(dim);
                observabilityMetrics.recordRateLimitRejected("group_fanout_" + dim);
            }
            log.info("触发扇出成本动态限流, groupId:{}, dim:{}, cost:{}, retryAfterMs:{}",
                    groupId, dim, result.totalCost(), result.retryAfterMs());
            throw new GlobalException("系统繁忙，请" + result.retryAfterMs() + "ms后重试");
        }
    }

    double readNodeBudgetFactor(Integer serverId) {
        if (serverId == null) {
            return 1.0;
        }
        long now = System.currentTimeMillis();
        long ttl = Math.max(100L, properties.getLoadCacheTtlMs());
        CachedLoad cached = nodeLoadCache.get(serverId);
        if (cached != null && now - cached.fetchedAtMs() < ttl) {
            return cached.budgetFactor();
        }
        double factor = 1.0;
        try {
            String raw = redis.opsForValue().get(RedisKey.IM_SERVER_LOAD_PREFIX + ":" + serverId);
            if (raw != null && !raw.isBlank()) {
                String[] parts = raw.split("\\|");
                if (parts.length >= 2) {
                    double parsed = Double.parseDouble(parts[1]);
                    if (Double.isFinite(parsed) && parsed > 0.0) {
                        factor = Math.max(0.1, Math.min(1.0, parsed));
                    }
                }
            }
        } catch (Exception ignored) {
            factor = 1.0;
        }
        nodeLoadCache.put(serverId, new CachedLoad(factor, now));
        return factor;
    }
}
