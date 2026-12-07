package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.entity.UserBlacklist;
import com.bx.implatform.vo.BlacklistVO;

import java.util.List;

public interface BlacklistService extends IService<UserBlacklist> {

    /**
     * 当前用户拉黑某人，重复拉黑不报错
     */
    void add(Long blackUserId);

    /**
     * 当前用户把某人移出黑名单
     */
    void remove(Long blackUserId);

    /**
     * 当前用户的黑名单
     */
    List<BlacklistVO> findBlacklist();

    /**
     * userId 是否拉黑了 targetId（单向）
     */
    boolean isBlacked(Long userId, Long targetId);

    /**
     * 双向检查：任一方拉黑了另一方都不允许互动，否则抛出业务异常
     *
     * @param selfId          发起方
     * @param targetId        对方
     * @param blockedByTarget 对方拉黑了我时的提示语
     */
    void checkInteraction(Long selfId, Long targetId, String blockedByTarget);

}
