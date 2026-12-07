package com.bx.implatform.open.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("open_oauth_client")
public class OpenOAuthClient {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String clientId;

    private String clientSecret;

    private String clientName;

    private String redirectUris;

    private String allowedScopes;

    private String webhookUrl;

    private String webhookSecret;

    private Integer status;

    private Date createdTime;

    private Date updatedTime;
}
