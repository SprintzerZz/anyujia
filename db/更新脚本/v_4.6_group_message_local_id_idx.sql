-- P3-03 群聊消息发送幂等配套索引（普通非唯一索引，用于 Redis 幂等键过期后的 DB 核验）
-- 注意：在确认生产历史数据无重复 (group_id, send_id, local_id) 冲突前，不直接加 UNIQUE 约束。
-- 排查历史冲突语句：
--   SELECT group_id, send_id, local_id, COUNT(*) AS cnt
--   FROM im_group_message
--   WHERE local_id IS NOT NULL AND local_id <> ''
--   GROUP BY group_id, send_id, local_id
--   HAVING cnt > 1
--   LIMIT 50;

ALTER TABLE `im_group_message`
    ADD INDEX `idx_group_send_local` (`group_id`, `send_id`, `local_id`);
