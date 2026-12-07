-- 黑名单：user_id 拉黑了 black_user_id；拦截私聊、加好友、联系房源、预约看房、发起合同、音视频通话（双向生效）
CREATE TABLE IF NOT EXISTS `im_user_blacklist`
(
    `id`            bigint   not null auto_increment primary key comment 'id',
    `user_id`       bigint   not null comment '用户id',
    `black_user_id` bigint   not null comment '被拉黑的用户id',
    `created_time`  datetime default CURRENT_TIMESTAMP comment '拉黑时间',
    unique key `uk_user_black` (`user_id`, `black_user_id`)
) ENGINE = InnoDB CHARSET = utf8mb4 comment '用户黑名单';

-- 离线推送设备：uni-push 2.0 的 push_clientid，一台设备同一时刻只归属一个用户
CREATE TABLE IF NOT EXISTS `im_user_push_device`
(
    `id`          bigint      not null auto_increment primary key comment 'id',
    `user_id`     bigint      not null comment '用户id',
    `cid`         varchar(64) not null comment 'uni-push 客户端标识',
    `platform`    varchar(16) comment '设备平台 android/ios/harmony',
    `update_time` datetime default CURRENT_TIMESTAMP comment '最后绑定时间',
    unique key `uk_cid` (`cid`),
    key `idx_user_id` (`user_id`)
) ENGINE = InnoDB CHARSET = utf8mb4 comment '用户推送设备';
