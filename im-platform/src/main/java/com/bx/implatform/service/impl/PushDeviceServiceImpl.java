package com.bx.implatform.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.bx.implatform.config.props.OfflinePushProperties;
import com.bx.implatform.dto.PushDeviceDTO;
import com.bx.implatform.entity.UserPushDevice;
import com.bx.implatform.mapper.UserPushDeviceMapper;
import com.bx.implatform.service.PushDeviceService;
import com.bx.implatform.session.SessionContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class PushDeviceServiceImpl extends ServiceImpl<UserPushDeviceMapper, UserPushDevice>
        implements PushDeviceService {

    private final OfflinePushProperties properties;

    @Transactional(rollbackFor = Exception.class)
    @Override
    public void bind(PushDeviceDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        String cid = dto.getCid().trim();
        // 设备换了账号：从其他账号解绑，避免把 A 的消息推到 B 正在用的手机上
        LambdaQueryWrapper<UserPushDevice> others = Wrappers.lambdaQuery();
        others.eq(UserPushDevice::getCid, cid);
        others.ne(UserPushDevice::getUserId, userId);
        this.remove(others);
        LambdaQueryWrapper<UserPushDevice> mine = Wrappers.lambdaQuery();
        mine.eq(UserPushDevice::getCid, cid);
        mine.eq(UserPushDevice::getUserId, userId);
        UserPushDevice device = this.getOne(mine);
        if (Objects.isNull(device)) {
            device = new UserPushDevice();
            device.setUserId(userId);
            device.setCid(cid);
        }
        device.setPlatform(dto.getPlatform());
        device.setUpdateTime(new Date());
        try {
            this.saveOrUpdate(device);
        } catch (DuplicateKeyException e) {
            // 同一设备并发绑定，唯一索引兜底，保留先到的记录即可
            log.info("推送设备重复绑定,userId:{},cid:{}", userId, cid);
        }
        trimDevices(userId);
        log.info("绑定推送设备,userId:{},平台:{}", userId, dto.getPlatform());
    }

    @Override
    public void unbind(String cid) {
        Long userId = SessionContext.getSession().getUserId();
        LambdaQueryWrapper<UserPushDevice> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserPushDevice::getCid, cid);
        wrapper.eq(UserPushDevice::getUserId, userId);
        this.remove(wrapper);
        log.info("解绑推送设备,userId:{}", userId);
    }

    @Override
    public List<String> findCids(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyList();
        }
        LambdaQueryWrapper<UserPushDevice> wrapper = Wrappers.lambdaQuery();
        wrapper.in(UserPushDevice::getUserId, userIds);
        wrapper.select(UserPushDevice::getCid);
        return this.list(wrapper).stream().map(UserPushDevice::getCid).distinct().collect(Collectors.toList());
    }

    /**
     * 只保留最近活跃的若干台设备，旧设备的 cid 可能早已失效
     */
    private void trimDevices(Long userId) {
        LambdaQueryWrapper<UserPushDevice> wrapper = Wrappers.lambdaQuery();
        wrapper.eq(UserPushDevice::getUserId, userId);
        wrapper.select(UserPushDevice::getId);
        wrapper.orderByDesc(UserPushDevice::getUpdateTime);
        wrapper.orderByDesc(UserPushDevice::getId);
        List<UserPushDevice> devices = this.list(wrapper);
        int max = Math.max(1, properties.getMaxDevicesPerUser());
        if (devices.size() > max) {
            List<Long> expired = devices.subList(max, devices.size()).stream().map(UserPushDevice::getId)
                    .collect(Collectors.toList());
            this.removeByIds(expired);
        }
    }
}
