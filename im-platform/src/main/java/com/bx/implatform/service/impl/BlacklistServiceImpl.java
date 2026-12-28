package com.bx.implatform.service.impl;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.User;
import com.bx.implatform.entity.UserBlacklist;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.UserBlacklistMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.vo.BlacklistVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BlacklistServiceImpl extends ServiceImpl<UserBlacklistMapper, UserBlacklist> implements BlacklistService {

    /**
     * 黑名单为空的用户也要缓存，用占位成员区分"已加载但为空"和"未加载"
     */
    private static final String LOADED_MARK = "-1";
    private static final long CACHE_DAYS = 1;

    /**
     * P4-09 单次 Lua 完成双向黑名单缓存存在性与成员检查（缓存命中时 4 次串行 RTT 合并为 1 次）。
     * KEYS[1]=cacheKey(selfId), KEYS[2]=cacheKey(targetId)
     * ARGV[1]=targetId, ARGV[2]=selfId
     * 返回：{existsSelf, selfBlockedTarget, existsTarget, targetBlockedSelf}
     */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> CHECK_INTERACTION_LUA = new DefaultRedisScript<>(
            "local e1 = redis.call('EXISTS', KEYS[1]); " +
                    "local b1 = e1 == 1 and redis.call('SISMEMBER', KEYS[1], ARGV[1]) or 0; " +
                    "local e2 = redis.call('EXISTS', KEYS[2]); " +
                    "local b2 = e2 == 1 and redis.call('SISMEMBER', KEYS[2], ARGV[2]) or 0; " +
                    "return {e1, b1, e2, b2}", List.class);

    private final UserMapper userMapper;
    private final StringRedisTemplate redis;

    @Autowired(required = false)
    private MessageObservabilityMetrics observabilityMetrics;

    void setObservabilityMetrics(MessageObservabilityMetrics observabilityMetrics) {
        this.observabilityMetrics = observabilityMetrics;
    }

    @Override
    public void add(Long blackUserId) {
        Long userId = SessionContext.getSession().getUserId();
        if (userId.equals(blackUserId)) {
            throw new GlobalException("不能拉黑自己");
        }
        if (Objects.isNull(userMapper.selectById(blackUserId))) {
            throw new GlobalException("用户不存在");
        }
        if (!exists(userId, blackUserId)) {
            UserBlacklist blacklist = new UserBlacklist();
            blacklist.setUserId(userId);
            blacklist.setBlackUserId(blackUserId);
            blacklist.setCreatedTime(new Date());
            try {
                this.save(blacklist);
            } catch (DuplicateKeyException ignored) {
                // 并发重复拉黑，唯一索引兜底
            }
        }
        evict(userId);
        log.info("拉黑用户,用户id:{},被拉黑id:{}", userId, blackUserId);
    }

    @Override
    public void remove(Long blackUserId) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<UserBlacklist> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserBlacklist::getUserId, userId);
        wrapper.eq(UserBlacklist::getBlackUserId, blackUserId);
        this.remove(wrapper);
        evict(userId);
        log.info("移出黑名单,用户id:{},被移出id:{}", userId, blackUserId);
    }

    @Override
    public List<BlacklistVO> findBlacklist() {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<UserBlacklist> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserBlacklist::getUserId, userId);
        wrapper.orderByDesc(UserBlacklist::getId);
        List<UserBlacklist> list = this.list(wrapper);
        if (list.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> ids = list.stream().map(UserBlacklist::getBlackUserId).collect(Collectors.toList());
        Map<Long, User> users = userMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
        List<BlacklistVO> vos = new ArrayList<>(list.size());
        for (UserBlacklist b : list) {
            BlacklistVO vo = new BlacklistVO();
            vo.setUserId(b.getBlackUserId());
            vo.setCreatedTime(b.getCreatedTime());
            User user = users.get(b.getBlackUserId());
            if (user != null) {
                vo.setNickName(user.getNickName());
                vo.setHeadImage(user.getHeadImageThumb());
            }
            vos.add(vo);
        }
        return vos;
    }

    @Override
    public boolean isBlacked(Long userId, Long targetId) {
        if (Objects.isNull(userId) || Objects.isNull(targetId)) {
            return false;
        }
        String key = cacheKey(userId);
        if (!Boolean.TRUE.equals(redis.hasKey(key))) {
            load(userId, key);
        }
        return Boolean.TRUE.equals(redis.opsForSet().isMember(key, targetId.toString()));
    }

    @Override
    public void checkInteraction(Long selfId, Long targetId, String blockedByTarget) {
        if (Objects.isNull(selfId) || Objects.isNull(targetId)) {
            return;
        }
        String selfKey = cacheKey(selfId);
        String targetKey = cacheKey(targetId);
        long luaStart = System.nanoTime();
        List<?> res = redis.execute(
                CHECK_INTERACTION_LUA,
                List.of(selfKey, targetKey),
                targetId.toString(),
                selfId.toString()
        );
        if (observabilityMetrics != null) {
            observabilityMetrics.recordPrivateLuaDuration("blacklist", System.nanoTime() - luaStart);
        }
        if (res != null && res.size() >= 4) {
            boolean selfLoaded = ((Number) res.get(0)).longValue() == 1L;
            boolean selfBlocked = ((Number) res.get(1)).longValue() == 1L;
            boolean targetLoaded = ((Number) res.get(2)).longValue() == 1L;
            boolean targetBlocked = ((Number) res.get(3)).longValue() == 1L;
            if (!selfLoaded) {
                load(selfId, selfKey);
                selfBlocked = Boolean.TRUE.equals(redis.opsForSet().isMember(selfKey, targetId.toString()));
            }
            if (selfBlocked) {
                throw new GlobalException("您已将对方加入黑名单，请先移出黑名单");
            }
            if (!targetLoaded) {
                load(targetId, targetKey);
                targetBlocked = Boolean.TRUE.equals(redis.opsForSet().isMember(targetKey, selfId.toString()));
            }
            if (targetBlocked) {
                throw new GlobalException(StrUtil.blankToDefault(blockedByTarget, "对方拒绝了您的请求"));
            }
            return;
        }
        // Fallback when Lua returns null (e.g. mock without script stubbing)
        if (isBlacked(selfId, targetId)) {
            throw new GlobalException("您已将对方加入黑名单，请先移出黑名单");
        }
        if (isBlacked(targetId, selfId)) {
            throw new GlobalException(StrUtil.blankToDefault(blockedByTarget, "对方拒绝了您的请求"));
        }
    }

    private boolean exists(Long userId, Long blackUserId) {
        LambdaQueryWrapper<UserBlacklist> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserBlacklist::getUserId, userId);
        wrapper.eq(UserBlacklist::getBlackUserId, blackUserId);
        return this.exists(wrapper);
    }

    private void load(Long userId, String key) {
        LambdaQueryWrapper<UserBlacklist> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserBlacklist::getUserId, userId);
        wrapper.select(UserBlacklist::getBlackUserId);
        List<String> members = new ArrayList<>();
        members.add(LOADED_MARK);
        this.list(wrapper).forEach(b -> members.add(b.getBlackUserId().toString()));
        redis.opsForSet().add(key, members.toArray(new String[0]));
        redis.expire(key, CACHE_DAYS, TimeUnit.DAYS);
    }

    private void evict(Long userId) {
        redis.delete(cacheKey(userId));
    }

    private String cacheKey(Long userId) {
        return StrUtil.join(":", RedisKey.IM_CACHE_BLACKLIST, userId);
    }
}
