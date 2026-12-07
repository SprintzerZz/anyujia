package com.boxim.legal.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
public class RedisService {
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    public <T> T getCacheObject(String key, Class<T> type) {
        String value = redis.opsForValue().get(key);
        if (value == null) return null;
        try { return mapper.readValue(value, type); }
        catch (Exception ex) { throw new IllegalStateException("Legal cache decode failed", ex); }
    }
    public <T> void setCacheObject(String key, T value, Long timeout, TimeUnit unit) {
        try { redis.opsForValue().set(key, mapper.writeValueAsString(value), timeout, unit); }
        catch (Exception ex) { throw new IllegalStateException("Legal cache write failed", ex); }
    }
    public Collection<String> keys(String pattern) {
        Set<String> keys = new java.util.HashSet<>();
        try (var cursor = redis.scan(org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match(pattern).count(100).build())) { cursor.forEachRemaining(keys::add); }
        return keys;
    }
    public boolean deleteObject(Collection<String> keys) {
        return !keys.isEmpty() && redis.delete(keys) > 0;
    }
}
