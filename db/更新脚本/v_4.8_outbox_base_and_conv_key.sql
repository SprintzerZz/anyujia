-- P4-FIX-01 & P4-FIX-04 兼容升级脚本：
-- 1) 对未执行过 v_open_1.0.sql 的基础库创建 open_webhook_outbox 表；
-- 2) 对已存在旧版 open_webhook_outbox 的升级库幂等补齐 claim_token / lease_until / conv_key 及相关索引；
-- 3) 回填存量 internal:% 内部事件的 conv_key 字段，支撑数据库侧按会话保序抢占。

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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='事务 Outbox（供内部业务事件与开放平台签名 Webhook 共用）';

DROP PROCEDURE IF EXISTS `sp_upgrade_open_webhook_outbox_p4`;
DELIMITER $$
CREATE PROCEDURE `sp_upgrade_open_webhook_outbox_p4`()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'open_webhook_outbox' AND COLUMN_NAME = 'conv_key'
    ) THEN
        ALTER TABLE `open_webhook_outbox`
            ADD COLUMN `conv_key` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '会话/聚合保序键' AFTER `client_id`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'open_webhook_outbox' AND COLUMN_NAME = 'claim_token'
    ) THEN
        ALTER TABLE `open_webhook_outbox`
            MODIFY COLUMN `status` TINYINT NOT NULL DEFAULT 0 COMMENT '0待发 1已发 2失败死信 3投递中',
            ADD COLUMN `claim_token` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '多实例抢占令牌' AFTER `next_retry_at`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'open_webhook_outbox' AND COLUMN_NAME = 'lease_until'
    ) THEN
        ALTER TABLE `open_webhook_outbox`
            ADD COLUMN `lease_until` DATETIME DEFAULT NULL COMMENT '投递租约截止时间' AFTER `claim_token`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'open_webhook_outbox' AND INDEX_NAME = 'idx_open_webhook_lease'
    ) THEN
        ALTER TABLE `open_webhook_outbox`
            ADD KEY `idx_open_webhook_lease` (`status`, `lease_until`, `id`);
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'open_webhook_outbox' AND INDEX_NAME = 'idx_open_webhook_client_conv_status'
    ) THEN
        ALTER TABLE `open_webhook_outbox`
            ADD KEY `idx_open_webhook_client_conv_status` (`client_id`, `conv_key`, `status`, `id`);
    END IF;
END$$
DELIMITER ;

CALL `sp_upgrade_open_webhook_outbox_p4`();
DROP PROCEDURE IF EXISTS `sp_upgrade_open_webhook_outbox_p4`;

-- 回填存量内部事件的 conv_key（幂等，可重复执行）
UPDATE `open_webhook_outbox`
SET `conv_key` = COALESCE(JSON_UNQUOTE(JSON_EXTRACT(`payload_json`, '$.convKey')), '')
WHERE `client_id` LIKE 'internal:%'
  AND (`conv_key` IS NULL OR `conv_key` = '')
  AND JSON_VALID(`payload_json`);
