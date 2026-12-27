package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.CollectionUtils;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.entity.GroupMemberInterval;
import com.bx.implatform.mapper.GroupMemberIntervalMapper;
import com.bx.implatform.service.GroupMemberIntervalService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class GroupMemberIntervalServiceImpl extends ServiceImpl<GroupMemberIntervalMapper, GroupMemberInterval>
        implements GroupMemberIntervalService {

    @Override
    public void recordJoin(Long groupId, Long userId, Date joinTime) {
        if (groupId == null || userId == null) {
            return;
        }
        recordJoinBatch(groupId, List.of(userId), joinTime);
    }

    @Override
    public void recordJoinBatch(Long groupId, Collection<Long> userIds, Date joinTime) {
        if (groupId == null || CollectionUtils.isEmpty(userIds)) {
            return;
        }
        Date effectiveJoin = joinTime == null ? new Date() : joinTime;
        Set<Long> distinctIds = new HashSet<>(userIds);
        // 幂等防重：已经在群（存在 quit_time IS NULL 开放区间）的成员不重复开启新区间
        LambdaQueryWrapper<GroupMemberInterval> openWrapper = Wrappers.lambdaQuery();
        openWrapper.select(GroupMemberInterval::getUserId);
        openWrapper.eq(GroupMemberInterval::getGroupId, groupId);
        openWrapper.in(GroupMemberInterval::getUserId, distinctIds);
        openWrapper.isNull(GroupMemberInterval::getQuitTime);
        Set<Long> alreadyOpen = this.list(openWrapper).stream()
                .map(GroupMemberInterval::getUserId)
                .collect(Collectors.toSet());

        List<GroupMemberInterval> toInsert = new ArrayList<>();
        for (Long uid : distinctIds) {
            if (uid == null || alreadyOpen.contains(uid)) {
                continue;
            }
            GroupMemberInterval interval = new GroupMemberInterval();
            interval.setGroupId(groupId);
            interval.setUserId(uid);
            interval.setJoinTime(effectiveJoin);
            interval.setQuitTime(null);
            toInsert.add(interval);
        }
        if (!toInsert.isEmpty()) {
            this.saveBatch(toInsert);
        }
    }

    @Override
    public void recordQuit(Long groupId, Long userId, Date quitTime) {
        if (groupId == null || userId == null) {
            return;
        }
        recordQuitBatch(groupId, List.of(userId), quitTime);
    }

    @Override
    public void recordQuitBatch(Long groupId, Collection<Long> userIds, Date quitTime) {
        if (groupId == null || CollectionUtils.isEmpty(userIds)) {
            return;
        }
        Date effectiveQuit = quitTime == null ? new Date() : quitTime;
        LambdaUpdateWrapper<GroupMemberInterval> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(GroupMemberInterval::getGroupId, groupId);
        wrapper.in(GroupMemberInterval::getUserId, userIds);
        wrapper.isNull(GroupMemberInterval::getQuitTime);
        wrapper.set(GroupMemberInterval::getQuitTime, effectiveQuit);
        this.update(wrapper);
    }

    @Override
    public void recordGroupDissolved(Long groupId, Date quitTime) {
        if (groupId == null) {
            return;
        }
        Date effectiveQuit = quitTime == null ? new Date() : quitTime;
        LambdaUpdateWrapper<GroupMemberInterval> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(GroupMemberInterval::getGroupId, groupId);
        wrapper.isNull(GroupMemberInterval::getQuitTime);
        wrapper.set(GroupMemberInterval::getQuitTime, effectiveQuit);
        this.update(wrapper);
    }

    @Override
    public List<GroupMemberInterval> findByGroupAndUserId(Long groupId, Long userId) {
        if (groupId == null || userId == null) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<GroupMemberInterval> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMemberInterval::getGroupId, groupId);
        wrapper.eq(GroupMemberInterval::getUserId, userId);
        wrapper.orderByAsc(GroupMemberInterval::getJoinTime);
        return this.list(wrapper);
    }

    @Override
    public Map<Long, List<GroupMemberInterval>> findByUserIdAndGroupIds(Long userId, Collection<Long> groupIds) {
        if (userId == null || CollectionUtils.isEmpty(groupIds)) {
            return Collections.emptyMap();
        }
        LambdaQueryWrapper<GroupMemberInterval> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(GroupMemberInterval::getUserId, userId);
        wrapper.in(GroupMemberInterval::getGroupId, groupIds);
        wrapper.orderByAsc(GroupMemberInterval::getJoinTime);
        List<GroupMemberInterval> list = this.list(wrapper);
        Map<Long, List<GroupMemberInterval>> map = new HashMap<>();
        for (GroupMemberInterval iv : list) {
            map.computeIfAbsent(iv.getGroupId(), k -> new ArrayList<>()).add(iv);
        }
        return map;
    }
}
