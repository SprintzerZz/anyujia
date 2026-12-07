package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 用户黑名单：userId 拉黑了 blackUserId
 */
@Data
@TableName("im_user_blacklist")
public class UserBlacklist {

    @TableId
    private Long id;

    private Long userId;

    private Long blackUserId;

    private Date createdTime;

}
