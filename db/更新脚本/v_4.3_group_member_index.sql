-- 群成员查询 (group_id, user_id) 走联合索引，避免 idx_group_id/idx_user_id 的 index_merge 交集
ALTER TABLE `im_group_member` DROP INDEX `idx_group_id`, ADD INDEX `idx_group_user_id` (`group_id`, `user_id`);
