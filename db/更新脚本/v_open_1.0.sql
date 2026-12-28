-- Box IM Open Platform v1.0: OAuth 2.0 (PKCE) + Signed Webhook Outbox for Personal Agent integration.
-- Safe to run multiple times (CREATE TABLE IF NOT EXISTS).

CREATE TABLE IF NOT EXISTS `open_oauth_client` (
    `id`              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `client_id`       VARCHAR(64)  NOT NULL COMMENT 'OAuth client_id',
    `client_secret`   VARCHAR(128) NOT NULL COMMENT 'SHA-256 hex of client_secret or plain in dev',
    `client_name`     VARCHAR(64)  NOT NULL COMMENT '展示名称',
    `redirect_uris`   VARCHAR(1024) NOT NULL COMMENT '逗号分隔的合法回调 URI',
    `allowed_scopes`  VARCHAR(512) NOT NULL COMMENT '允许申请的空格分隔 Scope',
    `webhook_url`     VARCHAR(512) DEFAULT '' COMMENT '签名 Webhook 接收地址',
    `webhook_secret`  VARCHAR(128) DEFAULT '' COMMENT 'HMAC-SHA256 签名密钥',
    `status`          TINYINT      NOT NULL DEFAULT 1 COMMENT '1启用 0禁用',
    `created_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `updated_time`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_open_client_id` (`client_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='开放平台 OAuth2 客户端';

CREATE TABLE IF NOT EXISTS `open_oauth_code` (
    `code`                  VARCHAR(64)  NOT NULL PRIMARY KEY,
    `client_id`             VARCHAR(64)  NOT NULL,
    `user_id`               BIGINT       NOT NULL,
    `scopes`                VARCHAR(512) NOT NULL,
    `redirect_uri`          VARCHAR(512) NOT NULL,
    `code_challenge`        VARCHAR(128) DEFAULT '',
    `code_challenge_method` VARCHAR(16)  DEFAULT 'S256',
    `used`                  TINYINT(1)   NOT NULL DEFAULT 0,
    `expires_at`            DATETIME     NOT NULL,
    `created_time`          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY `idx_open_code_user` (`user_id`, `expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OAuth2 一次性授权码 (PKCE)';

CREATE TABLE IF NOT EXISTS `open_oauth_token` (
    `id`                 BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `client_id`          VARCHAR(64)  NOT NULL,
    `user_id`            BIGINT       NOT NULL,
    `scopes`             VARCHAR(512) NOT NULL,
    `access_token_hash`  CHAR(64)     NOT NULL COMMENT 'SHA-256 hex of access_token',
    `refresh_token_hash` CHAR(64)     NOT NULL COMMENT 'SHA-256 hex of refresh_token',
    `access_expires_at`  DATETIME     NOT NULL,
    `refresh_expires_at` DATETIME     NOT NULL,
    `revoked`            TINYINT(1)   NOT NULL DEFAULT 0,
    `created_time`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `updated_time`       DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_open_access_hash` (`access_token_hash`),
    UNIQUE KEY `uk_open_refresh_hash` (`refresh_token_hash`),
    KEY `idx_open_token_user_client` (`user_id`, `client_id`, `revoked`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='OAuth2 用户授权令牌';

CREATE TABLE IF NOT EXISTS `open_webhook_outbox` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    `event_id`      VARCHAR(64)  NOT NULL,
    `client_id`     VARCHAR(64)  NOT NULL,
    `conv_key`      VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '会话/聚合保序键',
    `user_id`       BIGINT       NOT NULL,
    `event_type`    VARCHAR(48)  NOT NULL,
    `payload_json`  TEXT         NOT NULL,
    `status`        TINYINT      NOT NULL DEFAULT 0 COMMENT '0待发 1已发 2失败死信 3投递中',
    `retry_count`   INT          NOT NULL DEFAULT 0,
    `next_retry_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `claim_token`   VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '多实例抢占令牌',
    `lease_until`   DATETIME     DEFAULT NULL COMMENT '投递租约截止时间',
    `last_error`    VARCHAR(512) DEFAULT '',
    `created_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    `updated_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY `uk_open_webhook_event` (`event_id`),
    KEY `idx_open_webhook_pending` (`status`, `next_retry_at`, `id`),
    KEY `idx_open_webhook_lease` (`status`, `lease_until`, `id`),
    KEY `idx_open_webhook_client_conv_status` (`client_id`, `conv_key`, `status`, `id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='开放平台签名 Webhook Outbox';

-- 默认开发客户端（Personal Agent）
INSERT INTO `open_oauth_client`
    (`client_id`, `client_secret`, `client_name`, `redirect_uris`, `allowed_scopes`, `webhook_url`, `webhook_secret`, `status`)
VALUES
    ('personal-agent-mobile',
     'dev-personal-agent-secret',
     'Personal Agent 私人总管',
     'personalagent://oauth/boxim/callback,http://localhost:8000/api/v1/connectors/boxim/callback',
     'rent:profile.read rent:contract.read rent:house.read rent:chat.read rent:landlord_credit.read rent:appointment.read rent:legal.invoke rent:events.subscribe',
     'http://localhost:8000/api/v1/webhooks/boxim',
     'dev-boxim-webhook-secret',
     1)
ON DUPLICATE KEY UPDATE `updated_time` = CURRENT_TIMESTAMP;
