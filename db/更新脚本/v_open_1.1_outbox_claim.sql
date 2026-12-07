-- Box IM Open Platform v1.1: Upgrade open_webhook_outbox for multi-instance CAS claiming & lease reclaim.
-- Apply this script only on existing deployments that previously ran v_open_1.0.sql without claim_token/lease_until.

ALTER TABLE `open_webhook_outbox`
    MODIFY COLUMN `status` TINYINT NOT NULL DEFAULT 0 COMMENT '0待发 1已发 2失败死信 3投递中',
    ADD COLUMN `claim_token` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '多实例抢占令牌' AFTER `next_retry_at`,
    ADD COLUMN `lease_until` DATETIME DEFAULT NULL COMMENT '投递租约截止时间' AFTER `claim_token`,
    ADD KEY `idx_open_webhook_lease` (`status`, `lease_until`, `id`);
