package com.bx.implatform.open.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("open_oauth_token")
public class OpenOAuthToken {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String clientId;

    private Long userId;

    private String scopes;

    private String accessTokenHash;

    private String refreshTokenHash;

    private Date accessExpiresAt;

    private Date refreshExpiresAt;

    private Boolean revoked;

    private Date createdTime;

    private Date updatedTime;
}
