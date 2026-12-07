-- 群聊已读游标持久化表（Redis Hash 异步批量落库兜底，避免 Redis 异常导致群已读位置丢失）
CREATE TABLE IF NOT EXISTS `im_group_read_position`
(
    `group_id`      bigint   NOT NULL COMMENT '群id',
    `user_id`       bigint   NOT NULL COMMENT '用户id',
    `max_readed_id` bigint   NOT NULL DEFAULT 0 COMMENT '已读最大群消息id',
    `update_time`   datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`group_id`, `user_id`),
    KEY `idx_user_id` (`user_id`)
) ENGINE = InnoDB
  CHARSET = utf8mb4 COMMENT '群聊已读游标';
