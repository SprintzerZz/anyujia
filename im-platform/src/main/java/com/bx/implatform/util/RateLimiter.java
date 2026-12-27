package com.bx.implatform.util;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.bx.implatform.config.props.RateLimitProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 基于 Redis ZSET 的滑动窗口限流：窗口内每次请求占一个成员，score 为 Redis 服务器时间（毫秒），
 * 多实例共用同一时钟，不受应用服务器时间漂移影响
 */
@Slf4j
@Component
public class RateLimiter {

    private static final DefaultRedisScript<Long> SLIDING_WINDOW = new DefaultRedisScript<>(
            // Redis 5 以下需要显式开启效果复制，才能在 TIME 之后执行写命令；7.x 中该调用为空操作
            "if redis.replicate_commands then redis.replicate_commands() end; " +
                    "local t = redis.call('TIME'); " +
                    "local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000); " +
                    "local window = tonumber(ARGV[1]); local limit = tonumber(ARGV[2]); " +
                    "redis.call('ZREMRANGEBYSCORE', KEYS[1], 0, now - window); " +
                    "if redis.call('ZCARD', KEYS[1]) >= limit then return 0 end; " +
                    "redis.call('ZADD', KEYS[1], now, ARGV[3]); " +
                    "redis.call('PEXPIRE', KEYS[1], window); " +
                    "return 1", Long.class);

    private final StringRedisTemplate redis;
    private final RateLimitProperties properties;
    private final MessageObservabilityMetrics observabilityMetrics;

    public RateLimiter(StringRedisTemplate redis, RateLimitProperties properties) {
        this(redis, properties, (MessageObservabilityMetrics) null);
    }

    @Autowired
    public RateLimiter(StringRedisTemplate redis,
                       RateLimitProperties properties,
                       ObjectProvider<MessageObservabilityMetrics> metricsProvider) {
        this(redis, properties, metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public RateLimiter(StringRedisTemplate redis,
                       RateLimitProperties properties,
                       MessageObservabilityMetrics observabilityMetrics) {
        this.redis = redis;
        this.properties = properties;
        this.observabilityMetrics = observabilityMetrics;
    }

    /**
     * @return true 表示放行
     */
    public boolean tryAcquire(String scene, Long userId, RateLimitProperties.Rule rule) {
        if (!properties.isEnabled() || rule == null || rule.getLimit() <= 0 || rule.getWindowSeconds() <= 0) {
            return true;
        }
        String key = StrUtil.join(":", RedisKey.IM_RATE_LIMIT, scene, userId);
        try {
            Long allowed = redis.execute(SLIDING_WINDOW, List.of(key),
                    String.valueOf(rule.getWindowSeconds() * 1000L), String.valueOf(rule.getLimit()),
                    IdUtil.fastSimpleUUID());
            return allowed == null || allowed == 1L;
        } catch (Exception e) {
            // 限流是保护措施，Redis 异常时放行，避免限流组件本身导致消息发不出去
            log.warn("限流检查失败，放行,scene:{},userId:{}", scene, userId, e);
            return true;
        }
    }

    public void check(String scene, Long userId, RateLimitProperties.Rule rule) {
        if (!tryAcquire(scene, userId, rule)) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordRateLimitRejected(scene);
            }
            log.info("触发限流,scene:{},userId:{}", scene, userId);
            throw new GlobalException("操作过于频繁，请稍后再试");
        }
    }

    public void checkPrivateMessage(Long userId) {
        check("private_message", userId, properties.getPrivateMessage());
    }

    public void checkGroupMessage(Long userId) {
        check("group_message", userId, properties.getGroupMessage());
    }

    public void checkFriendAdd(Long userId) {
        check("friend_add", userId, properties.getFriendAdd());
    }

    public void checkMessageSync(Long userId) {
        check("message_sync", userId, properties.getMessageSync());
    }

    public void checkGroupSync(Long groupId) {
        check("group_sync", groupId, properties.getGroupSync());
    }

    public void checkMessageTail(Long userId) {
        check("message_tail", userId, properties.getMessageTail());
    }
}
