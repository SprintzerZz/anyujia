-- 私聊离线拉取：send_id = ? OR recv_id = ? 拆成两条查询，分别走 (recv_id,id) 和 (send_id,id) 倒序范围扫描；
-- send_time 索引用于计算离线时间窗口和归档截止位置对应的 id 下界。idx_recv_id 是 idx_recv_id_id 的前缀，删除。
ALTER TABLE `im_private_message`
    ADD INDEX `idx_recv_id_id` (`recv_id`, `id`),
    ADD INDEX `idx_send_id_id` (`send_id`, `id`),
    ADD INDEX `idx_send_time` (`send_time`),
    DROP INDEX `idx_recv_id`;

-- 冷热分离：主表只保留最近 im.message.archive.retention-days 天的消息，更早的由 MessageArchiveTask 搬到归档表。
-- 归档任务使用 INSERT ... SELECT *，主表以后加列时归档表必须同步加列。
CREATE TABLE IF NOT EXISTS `im_private_message_archive` LIKE `im_private_message`;
CREATE TABLE IF NOT EXISTS `im_group_message_archive` LIKE `im_group_message`;
