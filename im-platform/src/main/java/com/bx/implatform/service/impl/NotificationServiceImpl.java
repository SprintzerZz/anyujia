package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.imclient.IMClient;
import com.bx.imcommon.model.IMSystemMessage;
import com.bx.implatform.entity.Notification;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.mapper.NotificationMapper;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.util.BeanUtils;
import com.bx.implatform.vo.NotificationVO;
import com.bx.implatform.vo.PageVO;
import com.bx.implatform.vo.SystemMessageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationServiceImpl extends ServiceImpl<NotificationMapper, Notification>
    implements NotificationService {

    private final IMClient imClient;

    @Override
    public void notify(Long userId, NotificationType type, String title, String content, Long bizId) {
        Notification notification = new Notification();
        notification.setUserId(userId);
        notification.setType(type.code());
        notification.setTitle(title);
        notification.setContent(content);
        notification.setBizId(bizId);
        notification.setIsRead(false);
        notification.setCreatedTime(new Date());
        this.save(notification);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // 事务提交后再推送,避免客户端收到推送后查询不到通知
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    push(notification);
                }
            });
        } else {
            push(notification);
        }
    }

    @Override
    public PageVO<NotificationVO> findMine(Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Notification> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Notification::getUserId, userId);
        wrapper.orderByDesc(Notification::getId);
        Page<Notification> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        List<NotificationVO> vos = page.getRecords().stream().map(n -> BeanUtils.copyProperties(n, NotificationVO.class))
            .collect(Collectors.toList());
        return new PageVO<>(page.getTotal(), vos);
    }

    @Override
    public Long countUnread() {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Notification> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Notification::getUserId, userId);
        wrapper.eq(Notification::getIsRead, false);
        return this.count(wrapper);
    }

    @Override
    public void markRead(Long id) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaUpdateWrapper<Notification> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(Notification::getUserId, userId);
        wrapper.eq(!Objects.isNull(id), Notification::getId, id);
        wrapper.eq(Notification::getIsRead, false);
        wrapper.set(Notification::getIsRead, true);
        this.update(wrapper);
    }

    private void push(Notification notification) {
        try {
            SystemMessageVO vo = new SystemMessageVO();
            vo.setId(notification.getId());
            vo.setType(MessageType.SYSTEM_NOTIFY.code());
            vo.setContent(JSON.toJSONString(BeanUtils.copyProperties(notification, NotificationVO.class)));
            vo.setSendTime(notification.getCreatedTime());
            IMSystemMessage<SystemMessageVO> message = new IMSystemMessage<>();
            // recvIds为空会广播给所有在线用户,这里必须指定接收者
            message.getRecvIds().add(notification.getUserId());
            message.setSendResult(false);
            message.setData(vo);
            imClient.sendSystemMessage(message);
        } catch (Exception e) {
            // 推送失败不影响业务,用户打开通知列表时仍能看到
            log.error("推送站内通知失败,通知id:{}", notification.getId(), e);
        }
    }
}
