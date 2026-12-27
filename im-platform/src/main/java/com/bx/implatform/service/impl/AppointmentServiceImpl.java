package com.bx.implatform.service.impl;

import com.bx.implatform.service.BlacklistService;

import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.dto.AppointmentDTO;
import com.bx.implatform.dto.AppointmentRejectDTO;
import com.bx.implatform.entity.Appointment;
import com.bx.implatform.entity.House;
import com.bx.implatform.entity.User;
import com.bx.implatform.enums.AppointmentStatus;
import com.bx.implatform.enums.HouseStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.enums.NotificationType;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.AppointmentMapper;
import com.bx.implatform.mapper.UserMapper;
import com.bx.implatform.open.service.OpenWebhookService;
import com.bx.implatform.service.AppointmentService;
import com.bx.implatform.service.FriendService;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RentMessageSender;
import com.bx.implatform.util.SensitiveFilterUtil;
import com.bx.implatform.vo.AppointmentCardVO;
import com.bx.implatform.vo.AppointmentVO;
import com.bx.implatform.vo.PageVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AppointmentServiceImpl extends ServiceImpl<AppointmentMapper, Appointment> implements AppointmentService {

    private static final long MAX_AHEAD_MS = 30L * 24 * 3600 * 1000;

    private final HouseService houseService;
    private final FriendService friendService;
    private final BlacklistService blacklistService;
    private final NotificationService notificationService;
    private final RentMessageSender rentMessageSender;
    private final SensitiveFilterUtil sensitiveFilterUtil;
    private final UserMapper userMapper;
    private final ObjectProvider<OpenWebhookService> openWebhookServiceProvider;
    private final TransactionTemplate transactionTemplate;

    @Override
    public AppointmentVO create(AppointmentDTO dto) {
        UserSession session = SessionContext.getSession();
        Long tenantId = session.getUserId();
        House house = houseService.getById(dto.getHouseId());
        if (Objects.isNull(house) || house.getDeleted() || !HouseStatus.ONLINE.code().equals(house.getStatus())) {
            throw new GlobalException("房源不存在或已下架");
        }
        if (house.getLandlordId().equals(tenantId)) {
            throw new GlobalException("不能预约自己发布的房源");
        }
        blacklistService.checkInteraction(tenantId, house.getLandlordId(), "房东暂不接受您的预约");
        long now = System.currentTimeMillis();
        if (dto.getAppointTime() <= now) {
            throw new GlobalException("看房时间必须晚于当前时间");
        }
        if (dto.getAppointTime() > now + MAX_AHEAD_MS) {
            throw new GlobalException("只能预约30天内的看房时间");
        }
        LambdaQueryWrapper<Appointment> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Appointment::getHouseId, house.getId());
        wrapper.eq(Appointment::getTenantId, tenantId);
        wrapper.in(Appointment::getStatus, AppointmentStatus.PENDING.code(), AppointmentStatus.CONFIRMED.code());
        wrapper.gt(Appointment::getAppointTime, new Date(now));
        if (this.exists(wrapper)) {
            throw new GlobalException("您已预约过该房源,可在\"我的预约\"中查看");
        }
        Long landlordId = house.getLandlordId();
        if (!friendService.isFriend(tenantId, landlordId) || !friendService.isFriend(landlordId, tenantId)) {
            friendService.addFriend(tenantId, landlordId);
        }
        Appointment appointment = new Appointment();
        appointment.setHouseId(house.getId());
        appointment.setTenantId(tenantId);
        appointment.setLandlordId(landlordId);
        appointment.setAppointTime(new Date(dto.getAppointTime()));
        appointment.setPhone(dto.getPhone());
        appointment.setRemark(StrUtil.isBlank(dto.getRemark()) ? "" : sensitiveFilterUtil.filter(dto.getRemark().trim()));
        appointment.setStatus(AppointmentStatus.PENDING.code());
        appointment.setRejectReason("");
        appointment.setCreatedTime(new Date());
        appointment.setUpdatedTime(new Date());
        this.save(appointment);
        sendCard(appointment, house, tenantId, landlordId, appointment.getRemark());
        notificationService.notify(landlordId, NotificationType.APPOINTMENT, "收到新的看房预约",
            String.format("%s 预约了 %s 看房「%s」,请及时确认", session.getNickName(), formatTime(appointment),
                house.getTitle()), appointment.getId());
        log.info("预约看房,租客id:{},房源id:{},预约id:{}", tenantId, house.getId(), appointment.getId());
        return toVOs(List.of(appointment)).get(0);
    }

    @Override
    public void confirm(Long id) {
        Long userId = SessionContext.getSession().getUserId();
        Appointment appointment = getForLandlord(id, userId);
        if (appointment.getAppointTime().getTime() <= System.currentTimeMillis()) {
            throw new GlobalException("看房时间已过,无法确认");
        }
        House house = houseService.getById(appointment.getHouseId());
        transactionTemplate.executeWithoutResult(status -> {
            changeStatus(appointment, AppointmentStatus.PENDING, AppointmentStatus.CONFIRMED, "");
            notificationService.notify(appointment.getTenantId(), NotificationType.APPOINTMENT, "看房预约已确认",
                String.format("房东已确认您 %s 看房「%s」的预约", formatTime(appointment), house.getTitle()), id);
            openWebhookServiceProvider.ifAvailable(wh -> wh.publishTenantEvent(
                appointment.getTenantId(),
                "APPOINTMENT_CONFIRMED",
                Map.of(
                    "appointmentId", appointment.getId(),
                    "houseId", house.getId(),
                    "houseTitle", house.getTitle(),
                    "city", StrUtil.nullToEmpty(house.getCity()),
                    "district", StrUtil.nullToEmpty(house.getDistrict()),
                    "address", StrUtil.nullToEmpty(house.getAddress()),
                    "appointTime", appointment.getAppointTime().getTime()
                )
            ));
        });
        sendCard(appointment, house, userId, appointment.getTenantId(), "");
    }

    @Override
    public void reject(AppointmentRejectDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        Appointment appointment = getForLandlord(dto.getId(), userId);
        String reason = sensitiveFilterUtil.filter(dto.getReason().trim());
        changeStatus(appointment, AppointmentStatus.PENDING, AppointmentStatus.REJECTED, reason);
        House house = houseService.getById(appointment.getHouseId());
        sendCard(appointment, house, userId, appointment.getTenantId(), reason);
        notificationService.notify(appointment.getTenantId(), NotificationType.APPOINTMENT, "看房预约被拒绝",
            String.format("房东拒绝了您 %s 看房「%s」的预约,原因:%s", formatTime(appointment), house.getTitle(), reason),
            dto.getId());
    }

    @Override
    public void cancel(Long id) {
        Long userId = SessionContext.getSession().getUserId();
        Appointment appointment = this.getById(id);
        if (Objects.isNull(appointment) || !appointment.getTenantId().equals(userId)) {
            throw new GlobalException("预约不存在");
        }
        AppointmentStatus from = AppointmentStatus.fromCode(appointment.getStatus());
        if (from != AppointmentStatus.PENDING && from != AppointmentStatus.CONFIRMED) {
            throw new GlobalException("当前状态不能取消预约");
        }
        changeStatus(appointment, from, AppointmentStatus.CANCELED, "");
        House house = houseService.getById(appointment.getHouseId());
        sendCard(appointment, house, userId, appointment.getLandlordId(), "");
        notificationService.notify(appointment.getLandlordId(), NotificationType.APPOINTMENT, "看房预约已取消",
            String.format("租客取消了 %s 看房「%s」的预约", formatTime(appointment), house.getTitle()), id);
    }

    @Override
    public PageVO<AppointmentVO> findAsTenant(Integer status, Long pageNo, Long pageSize) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Appointment> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Appointment::getTenantId, userId);
        wrapper.eq(!Objects.isNull(status), Appointment::getStatus, status);
        wrapper.orderByDesc(Appointment::getId);
        Page<Appointment> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        return new PageVO<>(page.getTotal(), toVOs(page.getRecords()));
    }

    @Override
    public PageVO<AppointmentVO> findAsLandlord(Integer status, Long pageNo, Long pageSize,
        Long startTime, Long endTime, Long appointmentId) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<Appointment> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(Appointment::getLandlordId, userId);
        wrapper.eq(status != null, Appointment::getStatus, status);
        wrapper.eq(appointmentId != null, Appointment::getId, appointmentId);
        // 客户端按本地日历传入 [当日零点, 次日零点)，未传时沿用原列表顺序。
        if (startTime != null || endTime != null) {
            if (startTime == null || endTime == null || endTime <= startTime) {
                throw new GlobalException("预约时间范围无效");
            }
            wrapper.ge(Appointment::getAppointTime, new Date(startTime));
            wrapper.lt(Appointment::getAppointTime, new Date(endTime));
            wrapper.orderByAsc(Appointment::getAppointTime, Appointment::getId);
        } else {
            wrapper.orderByDesc(Appointment::getId);
        }
        Page<Appointment> page = this.page(new Page<>(pageNo, pageSize), wrapper);
        return new PageVO<>(page.getTotal(), toVOs(page.getRecords()));
    }

    private Appointment getForLandlord(Long id, Long userId) {
        Appointment appointment = this.getById(id);
        if (Objects.isNull(appointment) || !appointment.getLandlordId().equals(userId)) {
            throw new GlobalException("预约不存在");
        }
        if (!AppointmentStatus.PENDING.code().equals(appointment.getStatus())) {
            throw new GlobalException("该预约已处理");
        }
        return appointment;
    }

    private void changeStatus(Appointment appointment, AppointmentStatus from, AppointmentStatus to, String reason) {
        LambdaUpdateWrapper<Appointment> wrapper = Wrappers.lambdaUpdate();
        wrapper.eq(Appointment::getId, appointment.getId());
        wrapper.eq(Appointment::getStatus, from.code());
        wrapper.set(Appointment::getStatus, to.code());
        wrapper.set(Appointment::getRejectReason, reason);
        wrapper.set(Appointment::getUpdatedTime, new Date());
        if (!this.update(wrapper)) {
            throw new GlobalException("预约状态已变化,请刷新后重试");
        }
        appointment.setStatus(to.code());
        appointment.setRejectReason(reason);
    }

    /**
     * 状态变化时在聊天中发送一张卡片。发送者的所有终端都会收到推送,前端无需自行插入
     */
    private void sendCard(Appointment appointment, House house, Long sendId, Long recvId, String reason) {
        AppointmentCardVO card = new AppointmentCardVO();
        card.setAppointmentId(appointment.getId());
        card.setHouseId(house.getId());
        card.setTenantId(appointment.getTenantId());
        card.setTitle(house.getTitle());
        card.setCoverImage(house.getCoverImage());
        card.setAppointTime(appointment.getAppointTime().getTime());
        card.setStatus(appointment.getStatus());
        card.setStatusText(AppointmentStatus.fromCode(appointment.getStatus()).desc());
        card.setReason(reason);
        rentMessageSender.send(sendId, null, recvId, MessageType.APPOINTMENT_CARD, card);
    }

    private String formatTime(Appointment appointment) {
        return DateUtil.format(appointment.getAppointTime(), "MM月dd日 HH:mm");
    }

    private List<AppointmentVO> toVOs(List<Appointment> appointments) {
        if (appointments.isEmpty()) {
            return new ArrayList<>();
        }
        Set<Long> houseIds = appointments.stream().map(Appointment::getHouseId).collect(Collectors.toSet());
        Map<Long, House> houseMap = houseService.listByIds(houseIds).stream()
            .collect(Collectors.toMap(House::getId, Function.identity()));
        Set<Long> userIds = new HashSet<>();
        appointments.forEach(a -> {
            userIds.add(a.getTenantId());
            userIds.add(a.getLandlordId());
        });
        Map<Long, User> userMap = userMapper.selectBatchIds(userIds).stream()
            .collect(Collectors.toMap(User::getId, Function.identity()));
        return appointments.stream().map(a -> {
            AppointmentVO vo = new AppointmentVO();
            vo.setId(a.getId());
            vo.setHouseId(a.getHouseId());
            vo.setTenantId(a.getTenantId());
            vo.setLandlordId(a.getLandlordId());
            vo.setAppointTime(a.getAppointTime());
            vo.setPhone(a.getPhone());
            vo.setRemark(a.getRemark());
            vo.setStatus(a.getStatus());
            vo.setRejectReason(a.getRejectReason());
            vo.setCreatedTime(a.getCreatedTime());
            House house = houseMap.get(a.getHouseId());
            if (!Objects.isNull(house)) {
                vo.setHouseTitle(house.getTitle());
                vo.setHouseCover(house.getCoverImage());
                vo.setCommunity(house.getCommunity());
                vo.setPrice(house.getPrice());
            }
            User tenant = userMap.get(a.getTenantId());
            if (!Objects.isNull(tenant)) {
                vo.setTenantNickName(tenant.getNickName());
                vo.setTenantHeadImage(tenant.getHeadImageThumb());
            }
            User landlord = userMap.get(a.getLandlordId());
            if (!Objects.isNull(landlord)) {
                vo.setLandlordNickName(landlord.getNickName());
                vo.setLandlordHeadImage(landlord.getHeadImageThumb());
            }
            return vo;
        }).collect(Collectors.toList());
    }
}
