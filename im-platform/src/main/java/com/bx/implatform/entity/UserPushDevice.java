package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 用户推送设备（uni-push 2.0 的 push_clientid）
 */
@Data
@TableName("im_user_push_device")
public class UserPushDevice {

    @TableId
    private Long id;

    private Long userId;

    /**
     * uni-push 客户端标识，一台设备同一时刻只归属一个用户
     */
    private String cid;

    /**
     * 设备平台 android/ios/harmony
     */
    private String platform;

    private Date updateTime;

}
