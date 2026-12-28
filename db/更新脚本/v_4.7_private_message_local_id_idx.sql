-- P4-04 & P2-R04 私聊消息发送幂等数据库回源查询联合索引（幂等可执行，兼容新库与升级库）
-- 说明：仅建普通联合索引，禁止直接将全量历史索引改为唯一约束；待排查清理历史重复数据后再单独评估。

DROP PROCEDURE IF EXISTS `sp_add_private_local_id_idx_p4`;
DELIMITER $$
CREATE PROCEDURE `sp_add_private_local_id_idx_p4`()
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'im_private_message'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'im_private_message'
          AND INDEX_NAME = 'idx_private_conv_send_local'
    ) THEN
        ALTER TABLE `im_private_message`
            ADD KEY `idx_private_conv_send_local` (`conv_key`, `send_id`, `local_id`);
    END IF;

    IF EXISTS (
        SELECT 1 FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'im_private_message_archive'
    ) AND NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME = 'im_private_message_archive'
          AND INDEX_NAME = 'idx_private_conv_send_local'
    ) THEN
        ALTER TABLE `im_private_message_archive`
            ADD KEY `idx_private_conv_send_local` (`conv_key`, `send_id`, `local_id`);
    END IF;
END$$
DELIMITER ;

CALL `sp_add_private_local_id_idx_p4`();
DROP PROCEDURE IF EXISTS `sp_add_private_local_id_idx_p4`;
