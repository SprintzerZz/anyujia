package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.entity.GroupMemberInterval;

import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;

public interface GroupMemberIntervalService extends IService<GroupMemberInterval> {

    void recordJoin(Long groupId, Long userId, Date joinTime);

    void recordJoinBatch(Long groupId, Collection<Long> userIds, Date joinTime);

    void recordQuit(Long groupId, Long userId, Date quitTime);

    void recordQuitBatch(Long groupId, Collection<Long> userIds, Date quitTime);

    void recordGroupDissolved(Long groupId, Date quitTime);

    List<GroupMemberInterval> findByGroupAndUserId(Long groupId, Long userId);

    Map<Long, List<GroupMemberInterval>> findByUserIdAndGroupIds(Long userId, Collection<Long> groupIds);
}
