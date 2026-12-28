package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.bx.imclient.IMClient;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.util.RouteKeyUtil;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.vo.PrivateMessageVO;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * P4-07 / P1-R06 / P1-R07 / P2-R04 私聊消息多端送达回执跟踪（DB 消息级 + Redis 终端级独立跟踪）：
 * <ul>
 *     <li>彻底移除 1 小时 TTL 的独立 retryKey，消除百万级 Redis Key 内存膨胀；</li>
 *     <li>仅消费 V2 三段式成员，重试次数和领取令牌独立保存在 META。</li>
 *     <li>P1-R06 跨网关单调连接身份 {@code connGen} 绑定实际写入 Channel，阻止旧回调在 {@code TRACK_BATCH} 覆盖新连接，
 *         阻止旧 ACK、同毫秒同序号不同 Channel 或空代次误删新连接任务；</li>
 *     <li>P1-R07 将连接身份与 Worker 领取令牌 {@code claimToken|claimUntilMs} 分离（兼容首轮三段式 META 前缀
 *         {@code attempt|createdAtMs|connGen}），所有重试计次、补推、耗尽离线兜底与终端清理均受有效领取上下文保护。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeliveryAckTracker {

    private static final int SCAN_BATCH = 200;
    private static final long SCAN_BUDGET_MS = 500L;
    private static final long CLAIM_LEASE_MS = 15_000L;
    private static final long RECENT_ACK_BUCKET_TTL_SECONDS = 120L;

    /**
     * P4-FIX3-02(P1-02) 统一连接代次比较：
     * 0=相等，1=a更新，-1=a更旧（含空代次），-99=不可可靠排序或同数字前缀不同Channel冲突。
     * 规则：
     * - 显式版本 v3_{seq}_{serverId}_{ch} 按 Redis 单调序号字符串严格比较；
     * - 历史毫秒时间戳 (>=1e12) 与历史未加版本号的自增序号 (<1e12) 无法可靠排序：
     *   若能与权威活跃连接 activeGen 核实，以 activeGen 为准；否则返回 -99 拒绝覆盖或删除；
     * - v3 版本默认严格新于历史格式（除非 activeGen 明确指向另一方）。
     */
    private static final String LUA_COMPARE_GEN =
            "local function splitNums(g) " +
                    "  local u1 = string.find(g, '_', 1, true); " +
                    "  if not u1 then return tonumber(g), nil end; " +
                    "  local n1 = tonumber(string.sub(g, 1, u1 - 1)); " +
                    "  local u2 = string.find(g, '_', u1 + 1, true); " +
                    "  local n2 = u2 and tonumber(string.sub(g, u1 + 1, u2 - 1)) or tonumber(string.sub(g, u1 + 1)); " +
                    "  return n1, n2; " +
                    "end; " +
                    "local function cmpDecimalStr(a, b) " +
                    "  local na = string.gsub(a, '^0+', ''); if na == '' then na = '0' end; " +
                    "  local nb = string.gsub(b, '^0+', ''); if nb == '' then nb = '0' end; " +
                    "  if #na ~= #nb then return (#na > #nb) and 1 or -1 end; " +
                    "  if na == nb then return 0 end; " +
                    "  return (na > nb) and 1 or -1; " +
                    "end; " +
                    "local function classifyGen(g) " +
                    "  local v3seq = string.match(g, '^v3_(%d+)_'); " +
                    "  if v3seq then return 'v3', v3seq, nil end; " +
                    "  local n1, n2 = splitNums(g); " +
                    "  if n1 then " +
                    "    if n1 >= 1000000000000 then return 'legacy_ts', n1, n2 end; " +
                    "    return 'legacy_seq', n1, n2; " +
                    "  end; " +
                    "  return 'unknown', nil, nil; " +
                    "end; " +
                    "local function compareGen(a, b, activeGen) " +
                    "  if a == b then return 0 end; " +
                    "  if a == '' then return -1 end; " +
                    "  if b == '' then return 1 end; " +
                    "  local ka, a1, a2 = classifyGen(a); " +
                    "  local kb, b1, b2 = classifyGen(b); " +
                    "  if ka == 'v3' and kb == 'v3' then " +
                    "    local sc = cmpDecimalStr(a1, b1); " +
                    "    if sc ~= 0 then return sc end; " +
                    "    return -99; " +
                    "  end; " +
                    "  if activeGen and activeGen ~= '' then " +
                    "    if a == activeGen and b ~= activeGen then return 1 end; " +
                    "    if b == activeGen and a ~= activeGen then return -1 end; " +
                    "  end; " +
                    "  if ka == 'v3' and kb ~= 'v3' then return 1 end; " +
                    "  if kb == 'v3' and ka ~= 'v3' then return -1 end; " +
                    "  if ka == kb and (ka == 'legacy_seq' or ka == 'legacy_ts') then " +
                    "    if a1 > b1 then return 1 end; " +
                    "    if a1 < b1 then return -1 end; " +
                    "    if a2 and b2 then " +
                    "      if a2 > b2 then return 1 end; " +
                    "      if a2 < b2 then return -1 end; " +
                    "    end; " +
                    "    return -99; " +
                    "  end; " +
                    "  return -99; " +
                    "end; ";

    /** 兼容首轮三段式 META (attempt|created|connGen) 与第二轮五段式 META (attempt|created|connGen|claimToken|claimUntilMs) */
    private static final String LUA_PARSE_META =
            "local function splitPipe(raw) " +
                    "  local parts = {}; " +
                    "  local start = 1; " +
                    "  while true do " +
                    "    local pos = string.find(raw, '|', start, true); " +
                    "    if not pos then table.insert(parts, string.sub(raw, start)); break; end; " +
                    "    table.insert(parts, string.sub(raw, start, pos - 1)); " +
                    "    start = pos + 1; " +
                    "  end; " +
                    "  return parts; " +
                    "end; " +
                    "local function parseMeta(meta) " +
                    "  local parts = splitPipe(meta); " +
                    "  return tonumber(parts[1]) or 0, parts[2] or '0', parts[3] or '', parts[4] or '', tonumber(parts[5]) or 0; " +
                    "end; " +
                    "local function checkKeyType(k, expected) " +
                    "  if not k or k == '' then return true end; " +
                    "  local t = redis.call('TYPE', k)['ok']; " +
                    "  return t == 'none' or t == expected; " +
                    "end; ";

    private static final String CLAIM_QUARANTINED_ONLY_MARKER = "__QUARANTINED_ONLY__";

    /**
     * P1-R06 批量登记待确认任务（1 次 Lua RTT）：
     * - 按连接身份核对近期确认桶，吸收 ACK 先于写结果到达的竞态，且不阻挡新连接；
     * - 阻止旧连接回调（或空代次/冲突 Channel）覆盖或降级 META 中的新连接代次；
     * - 重复回调不递增重试次数，也不破坏进行中的有效 Worker 领取令牌。
     * KEYS[1]=WAIT_V2, KEYS[2]=META_HASH, KEYS[3]=RECENT_CUR, KEYS[4]=RECENT_PREV
     * ARGV[1]=deadlineMs, ARGV[2]=nowMs, ARGV[3..]=三元组 [member, connGen, activeConnGen]
     * 返回：{trackedCount, skippedRecentCount, staleRejectedCount}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> TRACK_BATCH = new DefaultRedisScript<>(
            LUA_COMPARE_GEN + LUA_PARSE_META +
                    "local deadline = tonumber(ARGV[1]); " +
                    "local nowMs = ARGV[2]; " +
                    "local nowNum = tonumber(nowMs) or 0; " +
                    "local tracked = 0; " +
                    "local skipped = 0; " +
                    "local stale = 0; " +
                    "for i = 3, #ARGV, 3 do " +
                    "  local member = ARGV[i]; " +
                    "  local connGen = ARGV[i + 1] or ''; " +
                    "  local activeGen = ARGV[i + 2] or ''; " +
                    "  local recentKey = (connGen ~= '') and (member .. '|' .. connGen) or member; " +
                    "  local alreadyAcked = (redis.call('SISMEMBER', KEYS[3], recentKey) == 1) " +
                    "      or (redis.call('SISMEMBER', KEYS[4], recentKey) == 1); " +
                    "  if alreadyAcked then " +
                    "    skipped = skipped + 1; " +
                    "  else " +
                    "    local meta = redis.call('HGET', KEYS[2], member); " +
                    "    if meta then " +
                    "      local attempt, created, metaGen, claimTok, claimUntil = parseMeta(meta); " +
                    "      local cmp = compareGen(connGen, metaGen, activeGen); " +
                    "      if cmp < 0 then " +
                    "        stale = stale + 1; " +
                    "      elseif cmp == 0 then " +
                    "        if claimTok ~= '' and claimUntil > nowNum then " +
                    "          redis.call('HSET', KEYS[2], member, tostring(attempt) .. '|' .. created .. '|' .. metaGen .. '|' .. claimTok .. '|' .. tostring(claimUntil)); " +
                    "        else " +
                    "          redis.call('HSET', KEYS[2], member, tostring(attempt) .. '|' .. created .. '|' .. metaGen); " +
                    "          redis.call('ZADD', KEYS[1], deadline, member); " +
                    "        end; " +
                    "        tracked = tracked + 1; " +
                    "      else " +
                    "        redis.call('HSET', KEYS[2], member, tostring(attempt) .. '|' .. created .. '|' .. connGen); " +
                    "        redis.call('ZADD', KEYS[1], deadline, member); " +
                    "        tracked = tracked + 1; " +
                    "      end; " +
                    "    else " +
                    "      if activeGen ~= '' and connGen ~= '' and compareGen(connGen, activeGen, activeGen) < 0 then " +
                    "        stale = stale + 1; " +
                    "      else " +
                    "        redis.call('HSET', KEYS[2], member, '0|' .. nowMs .. '|' .. connGen); " +
                    "        redis.call('ZADD', KEYS[1], deadline, member); " +
                    "        tracked = tracked + 1; " +
                    "      end; " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "return {tracked, skipped, stale}", List.class);

    /**
     * P1-R06 & P4-FIX3-02(P1-02) & P4-FIX3-03(P1-04) & P4-FIX4-02/03 批量清理指定终端的已确认任务：
     * - 仅当 ackGen 与 metaGen 相同或严格更新（compareGen >= 0）时允许清理；
     * - 禁止旧连接、空代次对非空新连接、历史时间戳误清自增序号、或同序号不同 Channel 互相确认；
     * - 清理时同步清除已隔离的 claim 异常记录（吸收 ACK 先到/后到）；
     * ARGV[1]=nowMs, ARGV[2]=recentTtlSeconds, ARGV[3..]=三元组 [member, ackConnGen, activeConnGen]
     * 返回：每个被清理任务的 createdAtMs（不在等待集合返回 -1；被连接代次校验拦截返回 -2）。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> ACK_BATCH = new DefaultRedisScript<>(
            LUA_COMPARE_GEN + LUA_PARSE_META +
                    "local ttl = tonumber(ARGV[2]); " +
                    "local res = {}; " +
                    "local wroteRecent = false; " +
                    "for i = 3, #ARGV, 3 do " +
                    "  local member = ARGV[i]; " +
                    "  local ackGen = ARGV[i + 1] or ''; " +
                    "  local activeGen = ARGV[i + 2] or ''; " +
                    "  local meta = redis.call('HGET', KEYS[2], member); " +
                    "  local allow = true; " +
                    "  local created = -1; " +
                    "  if meta then " +
                    "    local _, cStr, metaGen = parseMeta(meta); " +
                    "    local cNum = tonumber(cStr); " +
                    "    if cNum then created = cNum end; " +
                    "    if metaGen ~= '' then " +
                    "      local cmp = compareGen(ackGen, metaGen, activeGen); " +
                    "      if cmp < 0 then allow = false end; " +
                    "    end; " +
                    "  elseif activeGen ~= '' and ackGen ~= '' and compareGen(ackGen, activeGen, activeGen) < 0 then " +
                    "    allow = false; " +
                    "  end; " +
                    "  if allow then " +
                    "    redis.call('ZREM', KEYS[1], member); " +
                    "    redis.call('HDEL', KEYS[2], member); " +
                    "    redis.call('HDEL', KEYS[4], 'claim:' .. member); " +
                    "    local recentKey = (ackGen ~= '') and (member .. '|' .. ackGen) or member; " +
                    "    redis.call('SADD', KEYS[3], recentKey); " +
                    "    wroteRecent = true; " +
                    "    table.insert(res, created); " +
                    "  else " +
                    "    table.insert(res, -2); " +
                    "  end; " +
                    "end; " +
                    "if wroteRecent then redis.call('EXPIRE', KEYS[3], ttl); end; " +
                    "return res", List.class);

    /**
     * P1-R07 & P4-FIX4-02(P1-02 & P1-03) & P4-FIX4-03(P1-04) 多实例原子租约抢占到期任务：
     * <ul>
     *     <li>领取前验证全部键类型，任何类型错误立即拒绝并保留源队列；</li>
     *     <li>WAIT_V2 中缺 META、成员格式异常或 META 损坏的记录原子写入 ANOMALIES（保留原成员、原到期值与原因，
     *         重复隔离保持原记录幂等），核实隔离成功后移出热队列，并循环跳过队首异常避免阻塞后页。</li>
     * </ul>
     * ARGV[1]=nowMs, ARGV[2]=batchSize, ARGV[3]=claimLeaseUntilMs, ARGV[4]=claimToken
     * 返回扁平列表：[member1, claimedMeta1, ...] 或仅隔离控制标记。
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CLAIM_DUE = new DefaultRedisScript<>(
            LUA_COMPARE_GEN + LUA_PARSE_META +
                    "local nowStr = ARGV[1]; " +
                    "local now = tonumber(nowStr); " +
                    "local batch = tonumber(ARGV[2]); " +
                    "local leaseStr = ARGV[3]; " +
                    "local leaseUntil = tonumber(leaseStr); " +
                    "local claimTok = ARGV[4] or ''; " +
                    "if not now or not batch or batch <= 0 or not leaseUntil then " +
                    "  return redis.error_reply('ERR invalid claim args'); " +
                    "end; " +
                    "if not (checkKeyType(KEYS[1], 'zset') and checkKeyType(KEYS[2], 'hash') and checkKeyType(KEYS[3], 'hash')) then " +
                    "  return redis.error_reply('ERR invalid key type for ACK claim'); " +
                    "end; " +
                    "local anomSeq = 0; " +
                    "local function nextAid() " +
                    "  anomSeq = anomSeq + 1; " +
                    "  return claimTok .. '_' .. tostring(anomSeq); " +
                    "end; " +
                    "local function quarantine(anomalyKey, field, payload) " +
                    "  if not anomalyKey or anomalyKey == '' then return false end; " +
                    "  if redis.call('HEXISTS', anomalyKey, field) == 0 then " +
                    "    redis.call('HSET', anomalyKey, field, payload); " +
                    "  end; " +
                    "  return redis.call('HEXISTS', anomalyKey, field) == 1; " +
                    "end; " +
                    "local res = {}; " +
                    "local count = 0; " +
                    "local quarantined = 0; " +
                    "for round = 1, 4 do " +
                    "  if count >= batch then break end; " +
                    "  local due = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', nowStr, 'WITHSCORES', 'LIMIT', 0, batch); " +
                    "  if #due == 0 then break end; " +
                    "  local progressed = false; " +
                    "  for i = 1, #due, 2 do " +
                    "    if count >= batch then break end; " +
                    "    local member = due[i]; " +
                    "    local scoreStr = due[i + 1]; " +
                    "    local m, u, t = string.match(member, '^(%d+):(%d+):(%d+)$'); " +
                    "    if not m then " +
                    "      if quarantine(KEYS[3], 'claim:' .. member, 'invalid_member|' .. tostring(scoreStr) .. '|' .. nowStr .. '|aid=' .. nextAid()) then " +
                    "        redis.call('ZREM', KEYS[1], member); " +
                    "        quarantined = quarantined + 1; " +
                    "        progressed = true; " +
                    "      end; " +
                    "    else " +
                    "      local meta = redis.call('HGET', KEYS[2], member); " +
                    "      if not meta then " +
                    "        if quarantine(KEYS[3], 'claim:' .. member, 'missing_meta|' .. tostring(scoreStr) .. '|' .. nowStr .. '|aid=' .. nextAid()) then " +
                    "          redis.call('ZREM', KEYS[1], member); " +
                    "          quarantined = quarantined + 1; " +
                    "          progressed = true; " +
                    "        end; " +
                    "      else " +
                    "        local attRaw = string.match(meta, '^(%d+)|'); " +
                    "        if not attRaw then " +
                    "          if quarantine(KEYS[3], 'claim:' .. member, 'invalid_meta|' .. tostring(scoreStr) .. '|' .. nowStr .. '|aid=' .. nextAid() .. '|' .. meta) then " +
                    "            redis.call('ZREM', KEYS[1], member); " +
                    "            quarantined = quarantined + 1; " +
                    "            progressed = true; " +
                    "          end; " +
                    "        else " +
                    "          local attempt, created, connGen, curTok, curUntil = parseMeta(meta); " +
                    "          if curTok ~= '' and curUntil > now then " +
                    "            redis.call('ZADD', KEYS[1], curUntil, member); " +
                    "            progressed = true; " +
                    "          else " +
                    "            local newMeta = tostring(attempt) .. '|' .. created .. '|' .. connGen .. '|' .. claimTok .. '|' .. leaseStr; " +
                    "            redis.call('HSET', KEYS[2], member, newMeta); " +
                    "            redis.call('ZADD', KEYS[1], leaseUntil, member); " +
                    "            table.insert(res, member); " +
                    "            table.insert(res, newMeta); " +
                    "            count = count + 1; " +
                    "            progressed = true; " +
                    "          end; " +
                    "        end; " +
                    "      end; " +
                    "    end; " +
                    "  end; " +
                    "  if not progressed then break end; " +
                    "end; " +
                    "if count == 0 and quarantined > 0 then " +
                    "  return {'" + CLAIM_QUARANTINED_ONLY_MARKER + "', tostring(quarantined)}; " +
                    "end; " +
                    "return res", List.class);

    /**
     * P1-R07 & P4-FIX4-02(P1-03) 发起实际补推前原子校验并消耗一次领取资格：
     * - 校验任务存在、连接身份一致、Worker 领取令牌匹配且未过期、且当前 attempt < maxRetries；
     * - 成功时 attempt + 1、清空本次 claimToken/claimUntil（单次领取仅可消耗一次）并推进下次超时时间；
     * - 过期 Worker 或已被 ACK/重连覆盖/合并后达上限的任务均被拒绝。
     * KEYS[1]=WAIT_V2, KEYS[2]=META_HASH
     * ARGV[1]=member, ARGV[2]=expectedConnGen, ARGV[3]=claimToken, ARGV[4]=nowMs, ARGV[5]=nextDeadlineMs, ARGV[6]=maxRetries
     * 返回：递增后的新 attempt（>=1）；-1=任务不存在；-2=令牌不匹配或租约已过期；-3=连接身份已变更；-4=已达重试上限。
     */
    private static final DefaultRedisScript<Long> RECORD_RETRY_DISPATCH = new DefaultRedisScript<>(
            LUA_PARSE_META +
                    "local meta = redis.call('HGET', KEYS[2], ARGV[1]); " +
                    "if not meta then " +
                    "  redis.call('ZREM', KEYS[1], ARGV[1]); " +
                    "  return -1; " +
                    "end; " +
                    "local attempt, created, connGen, curTok, curUntil = parseMeta(meta); " +
                    "local now = tonumber(ARGV[4]) or 0; " +
                    "local maxRetries = tonumber(ARGV[6]) or 0; " +
                    "if curTok == '' or curTok ~= ARGV[3] or curUntil <= now then " +
                    "  return -2; " +
                    "end; " +
                    "if connGen ~= (ARGV[2] or '') then " +
                    "  return -3; " +
                    "end; " +
                    "if attempt >= maxRetries then " +
                    "  return -4; " +
                    "end; " +
                    "local nextAttempt = attempt + 1; " +
                    "redis.call('HSET', KEYS[2], ARGV[1], tostring(nextAttempt) .. '|' .. created .. '|' .. connGen); " +
                    "redis.call('ZADD', KEYS[1], tonumber(ARGV[5]), ARGV[1]); " +
                    "return nextAttempt", Long.class);

    /**
     * P1-R07 受领取令牌保护的任务终结/清理（用于消息撤回/已读/缺失或重试耗尽后的原子清理与单次离线兜底竞态裁决）。
     * KEYS[1]=WAIT_V2, KEYS[2]=META_HASH
     * ARGV[1]=member, ARGV[2]=expectedConnGen, ARGV[3]=claimToken, ARGV[4]=nowMs
     * 返回：1=校验通过并已清理；0=租约失效、令牌不匹配、连接已变更或任务已不存在。
     */
    private static final DefaultRedisScript<Long> COMPLETE_CLAIMED_TASK = new DefaultRedisScript<>(
            LUA_PARSE_META +
                    "local meta = redis.call('HGET', KEYS[2], ARGV[1]); " +
                    "if not meta then return 0 end; " +
                    "local _, _, connGen, curTok, curUntil = parseMeta(meta); " +
                    "local now = tonumber(ARGV[4]) or 0; " +
                    "if curTok == '' or curTok ~= ARGV[3] or curUntil <= now then return 0 end; " +
                    "if connGen ~= (ARGV[2] or '') then return 0 end; " +
                    "redis.call('ZREM', KEYS[1], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[2], ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P1-R06 & P1-R07 受连接身份保护的离线回调清理：
     * 仅当终端当前无活跃新连接、且待清理任务的连接代次不晚于离线回调连接代次时才允许清理，
     * 彻底阻止旧连接迟到的 NOT_ONLINE / NOT_FIND_CHANNEL 误删新连接等待任务。
     * KEYS[1]=WAIT_V2, KEYS[2]=META_HASH, KEYS[3]=ACTIVE_CONN_GEN_KEY
     * ARGV[1]=member, ARGV[2]=expectedConnGen
     * 返回：1=已清理；0=跳过（任务不存在或已属于新连接）。
     */
    private static final DefaultRedisScript<Long> CLEANUP_OFFLINE = new DefaultRedisScript<>(
            LUA_COMPARE_GEN + LUA_PARSE_META +
                    "local meta = redis.call('HGET', KEYS[2], ARGV[1]); " +
                    "if not meta then return 0 end; " +
                    "local expectedGen = ARGV[2] or ''; " +
                    "local activeGen = (KEYS[3] and KEYS[3] ~= '') and redis.call('GET', KEYS[3]) or false; " +
                    "local activeStr = ''; " +
                    "if activeGen then " +
                    "  activeStr = string.gsub(activeGen, '^\"(.*)\"$', '%1'); " +
                    "  if activeStr ~= '' then " +
                    "    if expectedGen == '' or expectedGen ~= activeStr then " +
                    "      return 0; " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "local _, _, metaGen = parseMeta(meta); " +
                    "if metaGen ~= '' then " +
                    "  if expectedGen == '' or compareGen(expectedGen, metaGen, activeStr) < 0 then " +
                    "    return 0; " +
                    "  end; " +
                    "end; " +
                    "redis.call('ZREM', KEYS[1], ARGV[1]); " +
                    "redis.call('HDEL', KEYS[2], ARGV[1]); " +
                    "return 1", Long.class);

    /**
     * P5-OPT-03：批量离线回调清理。先检查 META 是否存在，不存在直接跳过（省去 GET activeConnGen 与逐条网络 RTT）。
     * KEYS[1]=WAIT_V2, KEYS[2]=META_HASH
     * ARGV: 三元组 [member1, expectedGen1, activeConnGenKey1, ...]
     * 返回：实际清理条数。
     */
    private static final DefaultRedisScript<Long> CLEANUP_OFFLINE_BATCH = new DefaultRedisScript<>(
            LUA_COMPARE_GEN + LUA_PARSE_META +
                    "local cleaned = 0; " +
                    "for i = 1, #ARGV, 3 do " +
                    "  local member = ARGV[i]; " +
                    "  local meta = redis.call('HGET', KEYS[2], member); " +
                    "  if meta then " +
                    "    local expectedGen = ARGV[i + 1] or ''; " +
                    "    local activeKey = ARGV[i + 2] or ''; " +
                    "    local activeGen = (activeKey ~= '') and redis.call('GET', activeKey) or false; " +
                    "    local activeStr = ''; " +
                    "    local allow = true; " +
                    "    if activeGen then " +
                    "      activeStr = string.gsub(activeGen, '^\"(.*)\"$', '%1'); " +
                    "      if activeStr ~= '' and (expectedGen == '' or expectedGen ~= activeStr) then " +
                    "        allow = false; " +
                    "      end; " +
                    "    end; " +
                    "    if allow then " +
                    "      local _, _, metaGen = parseMeta(meta); " +
                    "      if metaGen ~= '' and (expectedGen == '' or compareGen(expectedGen, metaGen, activeStr) < 0) then " +
                    "        allow = false; " +
                    "      end; " +
                    "    end; " +
                    "    if allow then " +
                    "      redis.call('ZREM', KEYS[1], member); " +
                    "      redis.call('HDEL', KEYS[2], member); " +
                    "      cleaned = cleaned + 1; " +
                    "    end; " +
                    "  end; " +
                    "end; " +
                    "return cleaned", Long.class);

    private static final DefaultRedisScript<Long> CLEANUP_MEMBERS = new DefaultRedisScript<>(
                    "for i = 1, #ARGV do " +
                    "  redis.call('ZREM', KEYS[1], ARGV[i]); " +
                    "  redis.call('HDEL', KEYS[3], 'claim:' .. ARGV[i]); " +
                    "  redis.call('HDEL', KEYS[2], ARGV[i]); " +
                    "end; return #ARGV", Long.class);

    public record TrackItem(Long messageId, Long userId, Integer terminal, String connGen) {
    }

    private final DeliveryAckProperties properties;
    private final StringRedisTemplate redis;
    private final PrivateMessageBatchStore batchStore;
    private final PrivateMessageMapper privateMessageMapper;
    private final OfflinePushService offlinePushService;
    // IMClient -> 消息监听器 -> DeliveryAckTracker 构成循环依赖，需延迟注入
    @Lazy
    @Autowired
    private IMClient imClient;

    @Autowired(required = false)
    private MessageObservabilityMetrics observabilityMetrics;

    private volatile LongSupplier clock = System::currentTimeMillis;
    private volatile int scanBatchSize = SCAN_BATCH;

    void setImClient(IMClient imClient) {
        this.imClient = imClient;
    }

    void setObservabilityMetrics(MessageObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    void setClock(LongSupplier clock) {
        this.clock = clock != null ? clock : System::currentTimeMillis;
    }

    void setScanBatchSize(int scanBatchSize) {
        this.scanBatchSize = Math.max(1, Math.min(scanBatchSize, SCAN_BATCH));
    }

    @PostConstruct
    void registerMetrics() {
        if (observabilityMetrics != null) {
            observabilityMetrics.registerStoreGauge(
                    "im.private.ack.pending.count",
                    "Pending terminal-level private message delivery ACK tasks",
                    this,
                    DeliveryAckTracker::getPendingAckCount);
            observabilityMetrics.registerStoreGauge(
                    "im.private.ack.oldest.age.ms",
                    "Age in milliseconds of the oldest pending private delivery ACK task",
                    this,
                    DeliveryAckTracker::getOldestPendingAckAgeMs);
        }
    }

    public static String memberKey(Long messageId, Long userId, Integer terminal) {
        return StrUtil.join(":", messageId, userId, terminal);
    }

    static String recentBucketKey(long epochMinute) {
        return RedisKey.IM_DELIVERY_ACK_RECENT + ":" + epochMinute;
    }

    /** 读取指定 (userId, terminal) 在 Redis 中当前活跃连接的权威连接代次（用于 HTTP 离线拉取等无 WS 上下文入口）。 */
    public String getActiveConnGen(Long userId, Integer terminal) {
        if (userId == null || terminal == null) {
            return "";
        }
        try {
            return unquoteConnGen(redis.opsForValue().get(IMRedisKey.userConnGenKey(userId, terminal)));
        } catch (Exception e) {
            log.debug("读取终端当前活跃连接代次失败, userId={}, terminal={}", userId, terminal, e);
            return "";
        }
    }

    private Map<String, String> loadActiveConnGens(Collection<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        try {
            List<String> keyList = new ArrayList<>(keys);
            List<String> values = redis.opsForValue().multiGet(keyList);
            if (values == null || values.isEmpty()) {
                return Map.of();
            }
            Map<String, String> map = new HashMap<>(keyList.size());
            for (int i = 0; i < keyList.size() && i < values.size(); i++) {
                String clean = unquoteConnGen(values.get(i));
                if (!clean.isEmpty()) {
                    map.put(keyList.get(i), clean);
                }
            }
            return map;
        } catch (Exception e) {
            log.debug("批量读取终端当前活跃连接代次失败: {}", e.getMessage());
            return Map.of();
        }
    }

    private static String unquoteConnGen(String raw) {
        if (StrUtil.isBlank(raw)) {
            return "";
        }
        return raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")
                ? raw.substring(1, raw.length() - 1) : raw;
    }

    public long getPendingAckCount() {
        Long v2 = redis.opsForZSet().zCard(RedisKey.IM_DELIVERY_ACK_WAIT_V2);
        return v2 == null ? 0L : v2;
    }

    public long getOldestPendingAckAgeMs() {
        Set<String> first = redis.opsForZSet().range(RedisKey.IM_DELIVERY_ACK_WAIT_V2, 0, 0);
        if (first == null || first.isEmpty()) {
            return 0L;
        }
        Object meta = redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, first.iterator().next());
        if (meta == null) {
            return 0L;
        }
        long createdAt = parseCreatedAt(meta.toString());
        return createdAt > 0 ? Math.max(0L, clock.getAsLong() - createdAt) : 0L;
    }

    /** 兼容单条登记入口，内部统一走 Lua 批量脚本。 */
    public void track(Long messageId, Long userId, Integer terminal) {
        trackBatch(List.of(new TrackItem(messageId, userId, terminal, "")));
    }

    /**
     * P4-07 & P1-R06 批量登记终端级待确认任务（1 次 Lua 往返，按连接代次检查近期确认桶并阻止旧回调降级）。
     */
    public void trackBatch(List<TrackItem> items) {
        if (!properties.isEnabled() || items == null || items.isEmpty()) {
            return;
        }
        long nowMs = clock.getAsLong();
        long deadlineMs = nowMs + properties.getTimeoutSeconds() * 1000L;
        long curMin = nowMs / 60_000L;
        List<String> keys = List.of(
                RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                RedisKey.IM_DELIVERY_ACK_META,
                recentBucketKey(curMin),
                recentBucketKey(curMin - 1)
        );
        Set<String> activeKeys = new LinkedHashSet<>();
        for (TrackItem item : items) {
            if (item != null && item.messageId() != null && item.userId() != null && item.terminal() != null) {
                activeKeys.add(IMRedisKey.userConnGenKey(item.userId(), item.terminal()));
            }
        }
        Map<String, String> activeGenMap = loadActiveConnGens(activeKeys);

        List<String> args = new ArrayList<>(2 + items.size() * 3);
        args.add(Long.toString(deadlineMs));
        args.add(Long.toString(nowMs));
        for (TrackItem item : items) {
            if (item == null || item.messageId() == null || item.userId() == null || item.terminal() == null) {
                continue;
            }
            args.add(memberKey(item.messageId(), item.userId(), item.terminal()));
            args.add(item.connGen() == null ? "" : item.connGen());
            args.add(activeGenMap.getOrDefault(IMRedisKey.userConnGenKey(item.userId(), item.terminal()), ""));
        }
        if (args.size() <= 2) {
            return;
        }
        long luaStart = System.nanoTime();
        List<?> res = redis.execute(TRACK_BATCH, keys, args.toArray());
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateLuaDuration("ack_track", System.nanoTime() - luaStart);
            if (res != null && res.size() >= 2) {
                long tracked = ((Number) res.get(0)).longValue();
                long skipped = ((Number) res.get(1)).longValue();
                long stale = res.size() >= 3 ? ((Number) res.get(2)).longValue() : 0L;
                for (long i = 0; i < tracked; i++) {
                    observabilityMetrics.recordPrivateAckEvent("tracked");
                }
                for (long i = 0; i < skipped; i++) {
                    observabilityMetrics.recordPrivateAckEvent("skipped_recent");
                }
                for (long i = 0; i < stale; i++) {
                    observabilityMetrics.recordPrivateAckEvent("stale_track_ignored");
                }
            }
        }
    }

    /**
     * P4-07 & P1-R06 客户端送达回执到达后，仅清理该回执所属 (userId, terminal) 的待确认任务，
     * 严格校验连接代次防止旧连接、空代次或不同 Channel 误清或阻挡新连接任务。
     */
    public void acknowledgeBatch(List<IMDeliveryAck> acks) {
        if (!properties.isEnabled() || acks == null || acks.isEmpty()) {
            return;
        }
        long nowMs = clock.getAsLong();
        long curMin = nowMs / 60_000L;
        List<String> keys = List.of(
                RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                RedisKey.IM_DELIVERY_ACK_META,
                recentBucketKey(curMin),
                RedisKey.IM_DELIVERY_ACK_ANOMALIES
        );
        Set<String> activeKeys = new LinkedHashSet<>();
        for (IMDeliveryAck ack : acks) {
            if (ack != null && ack.getUserId() != null && ack.getTerminal() != null && ack.getIds() != null) {
                activeKeys.add(IMRedisKey.userConnGenKey(ack.getUserId(), ack.getTerminal()));
            }
        }
        Map<String, String> activeGenMap = loadActiveConnGens(activeKeys);

        List<String> args = new ArrayList<>();
        args.add(Long.toString(nowMs));
        args.add(Long.toString(RECENT_ACK_BUCKET_TTL_SECONDS));
        List<Integer> terminals = new ArrayList<>();
        for (IMDeliveryAck ack : acks) {
            if (ack == null || ack.getUserId() == null || ack.getTerminal() == null || ack.getIds() == null) {
                continue;
            }
            String connGen = ack.getConnGen() == null ? "" : ack.getConnGen();
            String activeGen = activeGenMap.getOrDefault(
                    IMRedisKey.userConnGenKey(ack.getUserId(), ack.getTerminal()), "");
            for (Long msgId : ack.getIds()) {
                if (msgId == null) {
                    continue;
                }
                args.add(memberKey(msgId, ack.getUserId(), ack.getTerminal()));
                args.add(connGen);
                args.add(activeGen);
                terminals.add(ack.getTerminal());
            }
        }
        if (args.size() <= 2) {
            return;
        }
        List<?> createdList = redis.execute(ACK_BATCH, keys, args.toArray());
        if (observabilityMetrics != null && createdList != null) {
            for (int i = 0; i < createdList.size() && i < terminals.size(); i++) {
                long created = ((Number) createdList.get(i)).longValue();
                if (created == -2L) {
                    observabilityMetrics.recordPrivateAckEvent("stale_conn_ignored");
                    continue;
                }
                observabilityMetrics.recordPrivateAckEvent("acked");
                if (created > 0 && nowMs >= created) {
                    observabilityMetrics.recordPrivateAckLatency(terminalLabel(terminals.get(i)), nowMs - created);
                }
            }
        }
    }

    /** 离线拉取后仅清理当前重连终端的待确认任务，不干扰该用户其他在线或假死终端。 */
    public void acknowledgeTerminal(Long userId, Integer terminal, Collection<Long> messageIds, String connGen) {
        if (!properties.isEnabled() || userId == null || terminal == null || messageIds == null || messageIds.isEmpty()) {
            return;
        }
        IMDeliveryAck ack = new IMDeliveryAck();
        ack.setUserId(userId);
        ack.setTerminal(terminal);
        ack.setIds(new ArrayList<>(messageIds));
        ack.setConnGen(connGen);
        acknowledgeBatch(List.of(ack));
    }

    /** 兼容无连接代次签名，内部转调受连接身份保护的离线清理入口。 */
    public void onTerminalOffline(Long messageId, Long userId, Integer terminal) {
        onTerminalOffline(messageId, userId, terminal, "");
    }

    /**
     * P1-R06 & P1-R07 网关回传目标终端离线/无通道时，复核终端权威连接与 META 连接身份后再清理，
     * 防止旧离线回调误删已重连的新连接任务。
     */
    public boolean onTerminalOffline(Long messageId, Long userId, Integer terminal, String expectedConnGen) {
        if (!properties.isEnabled() || messageId == null || userId == null || terminal == null) {
            return false;
        }
        Long cleaned = redis.execute(
                CLEANUP_OFFLINE,
                List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                        RedisKey.IM_DELIVERY_ACK_META,
                        IMRedisKey.userConnGenKey(userId, terminal)),
                memberKey(messageId, userId, terminal),
                expectedConnGen == null ? "" : expectedConnGen
        );
        boolean ok = cleaned != null && cleaned > 0;
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateAckEvent(ok ? "terminal_offline_cleaned" : "stale_offline_ignored");
        }
        return ok;
    }

    /**
     * P5-OPT-03：将 Kafka 监听器同批内的终端离线回调合并为单次 Lua 往返，未登记过的终端在 Lua 内一次 HGET 即短路。
     */
    public int onTerminalsOfflineBatch(List<TrackItem> items) {
        if (!properties.isEnabled() || items == null || items.isEmpty()) {
            return 0;
        }
        List<Object> args = new ArrayList<>(items.size() * 3);
        int valid = 0;
        for (TrackItem item : items) {
            if (item == null || item.messageId() == null || item.userId() == null || item.terminal() == null) {
                continue;
            }
            args.add(memberKey(item.messageId(), item.userId(), item.terminal()));
            args.add(item.connGen() == null ? "" : item.connGen());
            args.add(IMRedisKey.userConnGenKey(item.userId(), item.terminal()));
            valid++;
        }
        if (valid == 0) {
            return 0;
        }
        Long cleanedRaw = redis.execute(
                CLEANUP_OFFLINE_BATCH,
                List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META),
                args.toArray()
        );
        int cleaned = cleanedRaw == null ? 0 : cleanedRaw.intValue();
        int ignored = Math.max(0, valid - cleaned);
        if (observabilityMetrics != null) {
            for (int i = 0; i < cleaned; i++) {
                observabilityMetrics.recordPrivateAckEvent("terminal_offline_cleaned");
            }
            for (int i = 0; i < ignored; i++) {
                observabilityMetrics.recordPrivateAckEvent("stale_offline_ignored");
            }
        }
        return cleaned;
    }

    /** P1-04 消息撤回时取消该消息在接收方所有终端上的待确认补推任务。 */
    public void cancelMessage(Long messageId, Long recvId) {
        if (!properties.isEnabled() || messageId == null || recvId == null) {
            return;
        }
        List<String> members = new ArrayList<>();
        for (Integer terminal : IMTerminalType.validCodes()) {
            members.add(memberKey(messageId, recvId, terminal));
        }
        cleanupMembers(members);
    }

    @Scheduled(fixedDelay = 1000)
    public void scan() {
        if (!properties.isEnabled()) {
            return;
        }
        processDueTimeouts();
    }

    /**
     * P4-07 / P1-R07 / P4-FIX3-01(P1-01)：时间预算独立于业务时钟；
     * 每次领取、每条补推计次及终结前分别读取注入时钟，防止慢回源后沿用批次开始时间越权计次、补推或终结。
     */
    public int processDueTimeouts() {
        return processDueTimeoutsInternal(this.clock);
    }

    /**
     * 兼容显式起始时间调用：仍按单调时钟随执行推进当前时间，禁止在慢回源后冻结在起始时刻。
     */
    public int processDueTimeouts(long initialNowMs) {
        long startNanos = System.nanoTime();
        return processDueTimeoutsInternal(
                () -> initialNowMs + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
    }

    /** 单次调用 CLAIM_DUE（供测试验证隔离行为，生产由 processDueTimeoutsInternal 循环驱动）。 */
    List<?> claimDueOnce(long claimNowMs, String claimToken) {
        return redis.execute(
                CLAIM_DUE,
                List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                        RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES),
                Long.toString(claimNowMs),
                Integer.toString(scanBatchSize),
                Long.toString(claimNowMs + CLAIM_LEASE_MS),
                claimToken
        );
    }

    private int processDueTimeoutsInternal(LongSupplier activeClock) {
        if (!properties.isEnabled()) {
            return 0;
        }
        int totalProcessed = 0;
        long budgetDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SCAN_BUDGET_MS);
        try {
            while (System.nanoTime() < budgetDeadlineNanos) {
                long claimNowMs = activeClock.getAsLong();
                String claimToken = UUID.randomUUID().toString().replace("-", "");
                List<?> claimed = claimDueOnce(claimNowMs, claimToken);
                if (claimed == null || claimed.isEmpty()) {
                    break;
                }
                Object firstMarker = claimed.get(0);
                if (CLAIM_QUARANTINED_ONLY_MARKER.equals(firstMarker)) {
                    // 本页全为队首孤立异常并已安全隔离，继续推进扫描后页正常任务
                    continue;
                }
                int count = handleClaimedBatch(claimed, claimToken, activeClock);
                totalProcessed += count;
                if (claimed.size() < scanBatchSize * 2) {
                    break;
                }
            }
        } catch (Exception e) {
            log.error("送达回执超时扫描异常", e);
        }
        return totalProcessed;
    }

    private int handleClaimedBatch(List<?> claimed, String batchClaimToken, LongSupplier activeClock) {
        List<ParsedDueTask> tasks = new ArrayList<>(claimed.size() / 2);
        Set<Long> messageIds = new LinkedHashSet<>();
        List<String> malformed = new ArrayList<>();
        for (int i = 0; i + 1 < claimed.size(); i += 2) {
            String member = claimed.get(i).toString();
            String meta = claimed.get(i + 1).toString();
            String[] parts = member.split(":");
            if (parts.length != 3) {
                malformed.add(member);
                continue;
            }
            try {
                Long messageId = Long.valueOf(parts[0]);
                Long userId = Long.valueOf(parts[1]);
                Integer terminal = Integer.valueOf(parts[2]);
                ParsedMeta parsedMeta = parseMeta(meta);
                String effectiveToken = StrUtil.isNotBlank(parsedMeta.claimToken())
                        ? parsedMeta.claimToken() : batchClaimToken;
                tasks.add(new ParsedDueTask(member, messageId, userId, terminal,
                        parsedMeta.attempt(), parsedMeta.connGen(), effectiveToken));
                messageIds.add(messageId);
            } catch (NumberFormatException e) {
                malformed.add(member);
            }
        }
        if (!malformed.isEmpty()) {
            cleanupMembers(malformed);
        }
        if (tasks.isEmpty()) {
            return 0;
        }

        // 批量加载消息：先一次 HMGET 查 Redis 暂存，缺失的再一次 selectBatchIds 查 MySQL
        Map<Long, PrivateMessage> messageMap = new HashMap<>(batchStore.findPendingBatch(messageIds));
        List<Long> missingIds = new ArrayList<>();
        for (Long id : messageIds) {
            if (!messageMap.containsKey(id)) {
                missingIds.add(id);
            }
        }
        if (!missingIds.isEmpty()) {
            List<PrivateMessage> dbMessages = privateMessageMapper.selectBatchIds(missingIds);
            if (dbMessages != null) {
                for (PrivateMessage m : dbMessages) {
                    if (m != null && m.getId() != null) {
                        messageMap.put(m.getId(), m);
                    }
                }
            }
        }

        long retryTimeoutMs = Math.max(1000L, properties.getTimeoutSeconds() * 1000L);
        for (ParsedDueTask task : tasks) {
            try {
                PrivateMessage message = messageMap.get(task.messageId());
                // 决策 3 核心语义：
                // 仅在消息不存在、接收者不匹配、已撤回或已读时终止；
                // 绝不因 DB 消息级状态已是 DELIVERED（例如 Web 端先回了 ACK）而跳过假死 App 终端的补推与离线兜底！
                if (message == null
                        || !Objects.equals(message.getRecvId(), task.userId())
                        || MessageStatus.RECALL.code().equals(message.getStatus())
                        || MessageStatus.READED.code().equals(message.getStatus())) {
                    if (completeClaimedTask(task, activeClock)) {
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordPrivateAckEvent("expired_skip");
                        }
                    } else if (observabilityMetrics != null) {
                        observabilityMetrics.recordPrivateAckEvent("stale_worker_ignored");
                    }
                    continue;
                }
                PrivateMessageVO vo = BeanUtils.copyProperties(message, PrivateMessageVO.class);
                if (task.attempt() >= properties.getMaxRetries()) {
                    // P1-R07 & P4-FIX3-01：终结前重取当前时钟，仅当本次领取令牌原子赢得终结权后，才执行一次 App 幂等离线推送兜底
                    if (completeClaimedTask(task, activeClock)) {
                        if (observabilityMetrics != null) {
                            observabilityMetrics.recordPrivateAckEvent("timeout_offline");
                        }
                        log.info("送达回执超时且补推次数用尽,消息id:{},接收者:{},终端:{},已重试:{}",
                                task.messageId(), task.userId(), task.terminal(), task.attempt());
                        if (IMTerminalType.APP.code().equals(task.terminal())) {
                            offlinePushService.pushPrivate(vo, true);
                        }
                    } else if (observabilityMetrics != null) {
                        observabilityMetrics.recordPrivateAckEvent("stale_worker_ignored");
                    }
                    continue;
                }
                // P1-10 & P1-R07 & P4-FIX3-01 & P4-FIX4-02：发起实际补推前重取当前时钟，在 Lua 内校验任务、连接、领取令牌、有效期、重试上限
                long dispatchNowMs = activeClock.getAsLong();
                Long nextAttempt = redis.execute(
                        RECORD_RETRY_DISPATCH,
                        List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                        RedisKey.IM_DELIVERY_ACK_META),
                        task.member(),
                        task.connGen(),
                        task.claimToken(),
                        Long.toString(dispatchNowMs),
                        Long.toString(dispatchNowMs + retryTimeoutMs),
                        Integer.toString(properties.getMaxRetries())
                );
                if (nextAttempt == null || nextAttempt <= 0) {
                    // 期间已被 ACK 清理、租约已过期或被其他 Worker 接管、连接变更、或已达上限，禁止补推
                    if (nextAttempt != null && nextAttempt == -4L) {
                        if (completeClaimedTask(task, activeClock)) {
                            if (observabilityMetrics != null) {
                                observabilityMetrics.recordPrivateAckEvent("timeout_offline");
                            }
                            if (IMTerminalType.APP.code().equals(task.terminal())) {
                                offlinePushService.pushPrivate(vo, true);
                            }
                        } else if (observabilityMetrics != null) {
                            observabilityMetrics.recordPrivateAckEvent("stale_worker_ignored");
                        }
                    } else if (observabilityMetrics != null && nextAttempt != null && nextAttempt == -2L) {
                        observabilityMetrics.recordPrivateAckEvent("stale_worker_ignored");
                    }
                    continue;
                }
                IMPrivateMessage<PrivateMessageVO> sendMessage = new IMPrivateMessage<>();
                sendMessage.setSender(new IMUserInfo(message.getSendId(), IMTerminalType.UNKNOW.code()));
                sendMessage.setRecvId(task.userId());
                sendMessage.setRecvTerminals(List.of(task.terminal()));
                sendMessage.setSendToSelf(false);
                sendMessage.setSendResult(true);
                sendMessage.setRouteKey(RouteKeyUtil.privateRouteKey(message.getSendId(), task.userId()));
                sendMessage.setData(vo);
                imClient.sendPrivateMessage(sendMessage);
                if (observabilityMetrics != null) {
                    observabilityMetrics.recordPrivateAckEvent("timeout_retry");
                }
                log.info("送达回执超时补推,消息id:{},接收者:{},终端:{},第{}次",
                        task.messageId(), task.userId(), task.terminal(), nextAttempt);
            } catch (Exception e) {
                if (observabilityMetrics != null) {
                    observabilityMetrics.recordPrivateAckEvent("retry_send_error");
                }
                log.warn("单条送达回执超时补推异常（已隔离，不影响批次后续任务）, member={}", task.member(), e);
            }
        }
        return tasks.size();
    }

    private boolean completeClaimedTask(ParsedDueTask task, LongSupplier activeClock) {
        long completeNowMs = activeClock.getAsLong();
        Long ok = redis.execute(
                COMPLETE_CLAIMED_TASK,
                List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2, RedisKey.IM_DELIVERY_ACK_META),
                task.member(),
                task.connGen(),
                task.claimToken(),
                Long.toString(completeNowMs)
        );
        return ok != null && ok > 0;
    }

    private void cleanupMembers(List<String> members) {
        redis.execute(
                CLEANUP_MEMBERS,
                List.of(RedisKey.IM_DELIVERY_ACK_WAIT_V2,
                        RedisKey.IM_DELIVERY_ACK_META,
                        RedisKey.IM_DELIVERY_ACK_ANOMALIES),
                members.toArray()
        );
    }

    private record ParsedMeta(long attempt, long createdAtMs, String connGen, String claimToken, long claimUntilMs) {
    }

    private static ParsedMeta parseMeta(String meta) {
        if (meta == null || meta.isEmpty()) {
            return new ParsedMeta(0L, 0L, "", "", 0L);
        }
        String[] parts = meta.split("\\|", -1);
        long attempt = parts.length > 0 ? parseLongSafe(parts[0], 0L) : 0L;
        long created = parts.length > 1 ? parseLongSafe(parts[1], 0L) : 0L;
        String connGen = parts.length > 2 ? parts[2] : "";
        String claimToken = parts.length > 3 ? parts[3] : "";
        long claimUntil = parts.length > 4 ? parseLongSafe(parts[4], 0L) : 0L;
        return new ParsedMeta(attempt, created, connGen, claimToken, claimUntil);
    }

    private static long parseCreatedAt(String meta) {
        return parseMeta(meta).createdAtMs();
    }

    private static long parseLongSafe(String raw, long defaultVal) {
        if (raw == null || raw.isEmpty()) {
            return defaultVal;
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private static String terminalLabel(Integer terminal) {
        if (IMTerminalType.WEB.code().equals(terminal)) {
            return "web";
        }
        if (IMTerminalType.APP.code().equals(terminal)) {
            return "app";
        }
        if (IMTerminalType.PC.code().equals(terminal)) {
            return "pc";
        }
        return "other";
    }

    private record ParsedDueTask(String member, Long messageId, Long userId, Integer terminal,
                                 long attempt, String connGen, String claimToken) {
    }
}
