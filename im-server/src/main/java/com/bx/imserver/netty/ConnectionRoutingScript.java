package com.bx.imserver.netty;

import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.mq.RedisMQTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.util.List;

/**
 * P4-FIX3-02(P1-02 & P1-03)：统一连接代次分配、路由登记、心跳续期与断连清理的原子 Redis Lua 入口。
 * <ul>
 *     <li>同用户同终端的 {@code userServerIdKey}、{@code userConnGenKey}、{@code userConnSeqKey} 均共享
 *         {@code {userId}} Hash Tag，保证 Redis Cluster 同 Slot 原子执行；</li>
 *     <li>写入路由为纯十进制网关 ID、代次为显式版本 {@code v3_{seq}_{serverId}_{channelId}}，
 *         兼容 {@link RedisMQTemplate}（FastJson 数字解析）与 {@link StringRedisTemplate}；</li>
 *     <li>支持在未注入 {@code StringRedisTemplate} 时直接经 {@link RedisMQTemplate} 配合
 *         {@link StringRedisSerializer#UTF_8} 执行脚本。</li>
 * </ul>
 */
public final class ConnectionRoutingScript {

    private static final String LUA_UNQUOTE =
            "local function unquote(v) " +
                    "  if not v then return '' end; " +
                    "  return string.gsub(v, '^\"(.*)\"$', '%1'); " +
                    "end; ";

    /**
     * 原子登录登记：单次 Lua 内完成单调序号递增、路由与活跃代次双写、相同 TTL 设置，并返回先前路由与代次供踢线判断。
     * KEYS[1]=userServerIdKey, KEYS[2]=userConnGenKey, KEYS[3]=userConnSeqKey
     * ARGV[1]=serverIdStr, ARGV[2]=channelUniqueId, ARGV[3]=ttlSeconds
     * 返回：{newConnGen, prevServerId, prevConnGen}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ATOMIC_LOGIN_REGISTER = new DefaultRedisScript<>(
            LUA_UNQUOTE +
                    "local prevServer = unquote(redis.call('GET', KEYS[1])); " +
                    "local prevGen = unquote(redis.call('GET', KEYS[2])); " +
                    "local seq = redis.call('INCR', KEYS[3]); " +
                    "local connGen = 'v3_' .. tostring(seq) .. '_' .. ARGV[1] .. '_' .. ARGV[2]; " +
                    "local ttl = tonumber(ARGV[3]); " +
                    "redis.call('SET', KEYS[1], ARGV[1], 'EX', ttl); " +
                    "redis.call('SET', KEYS[2], connGen, 'EX', ttl); " +
                    "return {connGen, prevServer, prevGen}", List.class);

    /**
     * 原子心跳续期：核实当前网关 ID 与完整连接代次匹配后，同时为两键续期相同 TTL。
     * KEYS[1]=userServerIdKey, KEYS[2]=userConnGenKey
     * ARGV[1]=serverIdStr, ARGV[2]=expectedConnGen, ARGV[3]=ttlSeconds
     * 返回：1=已原子续期；0=连接已被替换或不存在，拒绝续期。
     */
    private static final DefaultRedisScript<Long> ATOMIC_HEARTBEAT_RENEW = new DefaultRedisScript<>(
            LUA_UNQUOTE +
                    "local curServer = unquote(redis.call('GET', KEYS[1])); " +
                    "local curGen = unquote(redis.call('GET', KEYS[2])); " +
                    "if curServer ~= ARGV[1] then return 0 end; " +
                    "if curGen ~= '' or ARGV[2] ~= '' then " +
                    "  if curGen ~= ARGV[2] then return 0 end; " +
                    "end; " +
                    "local ttl = tonumber(ARGV[3]); " +
                    "redis.call('EXPIRE', KEYS[1], ttl); " +
                    "if curGen ~= '' then redis.call('EXPIRE', KEYS[2], ttl); end; " +
                    "return 1", Long.class);

    /**
     * 原子断连清理：核实当前网关 ID 与完整连接代次匹配后，同时删除路由键与活跃代次键。
     * KEYS[1]=userServerIdKey, KEYS[2]=userConnGenKey
     * ARGV[1]=serverIdStr, ARGV[2]=expectedConnGen
     * 返回：1=已原子清理（可发布 OFFLINE 事件）；0=连接已被新连接接管或已过期（禁止清理与发布 OFFLINE）。
     */
    private static final DefaultRedisScript<Long> ATOMIC_DISCONNECT_CLEANUP = new DefaultRedisScript<>(
            LUA_UNQUOTE +
                    "local curServer = unquote(redis.call('GET', KEYS[1])); " +
                    "local curGen = unquote(redis.call('GET', KEYS[2])); " +
                    "if curServer ~= ARGV[1] then return 0 end; " +
                    "if curGen ~= '' or ARGV[2] ~= '' then " +
                    "  if curGen ~= ARGV[2] then return 0 end; " +
                    "end; " +
                    "redis.call('DEL', KEYS[1]); " +
                    "redis.call('DEL', KEYS[2]); " +
                    "return 1", Long.class);

    private ConnectionRoutingScript() {
    }

    public record LoginRegisterResult(String connGen, Long prevServerId, String prevConnGen) {
    }

    public static LoginRegisterResult atomicLoginRegister(StringRedisTemplate stringRedisTemplate,
                                                          RedisMQTemplate redisMQTemplate,
                                                          Long userId,
                                                          Integer terminal,
                                                          Long serverId,
                                                          String channelUniqueId,
                                                          long ttlSeconds) {
        List<String> keys = List.of(
                IMRedisKey.userServerIdKey(userId, terminal),
                IMRedisKey.userConnGenKey(userId, terminal),
                IMRedisKey.userConnSeqKey(userId, terminal)
        );
        String serverIdStr = String.valueOf(serverId);
        String ttlStr = Long.toString(ttlSeconds);
        List<?> res = executeList(stringRedisTemplate, redisMQTemplate, ATOMIC_LOGIN_REGISTER,
                keys, serverIdStr, channelUniqueId, ttlStr);
        if (res == null || res.isEmpty() || res.get(0) == null) {
            return null;
        }
        String connGen = unquote(res.get(0).toString());
        if (StrUtil.isBlank(connGen)) {
            return null;
        }
        Long prevServerId = null;
        if (res.size() > 1 && res.get(1) != null) {
            String prevStr = unquote(res.get(1).toString());
            if (StrUtil.isNotBlank(prevStr)) {
                try {
                    prevServerId = Long.parseLong(prevStr);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        String prevConnGen = (res.size() > 2 && res.get(2) != null) ? unquote(res.get(2).toString()) : "";
        return new LoginRegisterResult(connGen, prevServerId, prevConnGen);
    }

    public static boolean atomicHeartbeatRenew(StringRedisTemplate stringRedisTemplate,
                                               RedisMQTemplate redisMQTemplate,
                                               Long userId,
                                               Integer terminal,
                                               Long serverId,
                                               String expectedConnGen,
                                               long ttlSeconds) {
        List<String> keys = List.of(
                IMRedisKey.userServerIdKey(userId, terminal),
                IMRedisKey.userConnGenKey(userId, terminal)
        );
        Long ok = executeLong(stringRedisTemplate, redisMQTemplate, ATOMIC_HEARTBEAT_RENEW,
                keys, String.valueOf(serverId), expectedConnGen == null ? "" : expectedConnGen,
                Long.toString(ttlSeconds));
        return ok != null && ok > 0;
    }

    public static boolean atomicDisconnectCleanup(StringRedisTemplate stringRedisTemplate,
                                                  RedisMQTemplate redisMQTemplate,
                                                  Long userId,
                                                  Integer terminal,
                                                  Long serverId,
                                                  String expectedConnGen) {
        List<String> keys = List.of(
                IMRedisKey.userServerIdKey(userId, terminal),
                IMRedisKey.userConnGenKey(userId, terminal)
        );
        Long ok = executeLong(stringRedisTemplate, redisMQTemplate, ATOMIC_DISCONNECT_CLEANUP,
                keys, String.valueOf(serverId), expectedConnGen == null ? "" : expectedConnGen);
        return ok != null && ok > 0;
    }

    /** 解析 v3_{seq}_{serverId}_{ch} 中的单调序号；非 v3 格式返回 -1。 */
    public static long parseV3Seq(String connGen) {
        if (connGen == null || !connGen.startsWith("v3_")) {
            return -1L;
        }
        int next = connGen.indexOf('_', 3);
        if (next <= 3) {
            return -1L;
        }
        try {
            return Long.parseLong(connGen.substring(3, next));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<?> executeList(StringRedisTemplate srt,
                                       RedisMQTemplate mqTemplate,
                                       DefaultRedisScript<List> script,
                                       List<String> keys,
                                       Object... args) {
        if (srt != null) {
            return srt.execute(script, keys, args);
        }
        return mqTemplate.execute(script, StringRedisSerializer.UTF_8,
                (RedisSerializer) StringRedisSerializer.UTF_8, keys, args);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Long executeLong(StringRedisTemplate srt,
                                    RedisMQTemplate mqTemplate,
                                    DefaultRedisScript<Long> script,
                                    List<String> keys,
                                    Object... args) {
        if (srt != null) {
            return srt.execute(script, keys, args);
        }
        return mqTemplate.execute(script, StringRedisSerializer.UTF_8,
                (RedisSerializer) StringRedisSerializer.UTF_8, keys, args);
    }

    private static String unquote(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        return raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")
                ? raw.substring(1, raw.length() - 1) : raw;
    }
}
