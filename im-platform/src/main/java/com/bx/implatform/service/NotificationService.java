package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.entity.Notification;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.vo.NotificationVO;
import com.bx.implatform.vo.PageVO;

public interface NotificationService extends IService<Notification> {

    /**
     * 发送站内通知:持久化并实时推送给在线终端。在事务中调用时,推送延迟到事务提交后
     *
     * @param userId  接收用户id
     * @param type    通知类型
     * @param title   标题
     * @param content 内容
     * @param bizId   关联业务id
     */
    void notify(Long userId, NotificationType type, String title, String content, Long bizId);

    /**
     * 分页查询当前用户的通知
     */
    PageVO<NotificationVO> findMine(Long pageNo, Long pageSize);

    /**
     * 当前用户未读通知数
     */
    Long countUnread();

    /**
     * 标记已读
     *
     * @param id 通知id,为空表示全部已读
     */
    void markRead(Long id);
}
