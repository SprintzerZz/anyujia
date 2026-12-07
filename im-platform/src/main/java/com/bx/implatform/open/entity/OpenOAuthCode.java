package com.bx.implatform.open.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("open_oauth_code")
public class OpenOAuthCode {

    @TableId(type = IdType.INPUT)
    private String code;

    private String clientId;

    private Long userId;

    private String scopes;

    private String redirectUri;

    private String codeChallenge;

    private String codeChallengeMethod;

    private Boolean used;

    private Date expiresAt;

    private Date createdTime;
}
