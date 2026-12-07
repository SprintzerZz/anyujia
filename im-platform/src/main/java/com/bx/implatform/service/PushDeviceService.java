package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.PushDeviceDTO;
import com.bx.implatform.entity.UserPushDevice;

import java.util.Collection;
import java.util.List;

public interface PushDeviceService extends IService<UserPushDevice> {

    /**
     * 当前用户绑定推送设备；同一设备换账号登录时会从原账号解绑
     */
    void bind(PushDeviceDTO dto);

    /**
     * 当前用户解绑推送设备（退出登录时调用）
     */
    void unbind(String cid);

    /**
     * 查询用户的推送设备 cid
     */
    List<String> findCids(Collection<Long> userIds);

}
