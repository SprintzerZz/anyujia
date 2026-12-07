-- 1 房东 → N 房源场景：消息级挂载 ref_house_id（方案 A，不拆分好友会话）
-- 归档表由 MessageArchiveTask 使用 INSERT ... SELECT *，主表加列时归档表必须同步加列保持列顺序完全一致。
ALTER TABLE `im_private_message`
    ADD COLUMN `ref_house_id` bigint DEFAULT NULL COMMENT '关联房源id(可选,用于同一房东多套房聊天上下文隔离)' AFTER `send_time`,
    ADD INDEX `idx_conv_ref_house` (`conv_key`, `ref_house_id`, `seq_no`);

ALTER TABLE `im_private_message_archive`
    ADD COLUMN `ref_house_id` bigint DEFAULT NULL COMMENT '关联房源id(可选,用于同一房东多套房聊天上下文隔离)' AFTER `send_time`,
    ADD INDEX `idx_conv_ref_house` (`conv_key`, `ref_house_id`, `seq_no`);
