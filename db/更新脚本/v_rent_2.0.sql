-- 租房业务第二期：省份字段、收藏、浏览足迹、预约看房、举报、站内通知

ALTER TABLE `rent_house` ADD COLUMN `province` varchar(32) NOT NULL DEFAULT '' COMMENT '省份' AFTER `landlord_id`;

create table `rent_house_favorite`
(
    `id`           bigint   not null auto_increment primary key comment 'id',
    `user_id`      bigint   not null comment '用户id',
    `house_id`     bigint   not null comment '房源id',
    `created_time` datetime default current_timestamp comment '收藏时间',
    unique key `idx_user_house` (`user_id`, `house_id`),
    key `idx_house_id` (`house_id`)
) engine = innodb charset = utf8mb4 comment '房源收藏';

create table `rent_house_view_history`
(
    `id`        bigint   not null auto_increment primary key comment 'id',
    `user_id`   bigint   not null comment '用户id',
    `house_id`  bigint   not null comment '房源id',
    `view_time` datetime not null comment '最近浏览时间',
    unique key `idx_user_house` (`user_id`, `house_id`),
    key `idx_user_time` (`user_id`, `view_time`)
) engine = innodb charset = utf8mb4 comment '房源浏览足迹';

create table `rent_appointment`
(
    `id`            bigint       not null auto_increment primary key comment 'id',
    `house_id`      bigint       not null comment '房源id',
    `tenant_id`     bigint       not null comment '租客id',
    `landlord_id`   bigint       not null comment '房东id',
    `appoint_time`  datetime     not null comment '看房时间',
    `phone`         varchar(20)  not null comment '租客联系电话',
    `remark`        varchar(255) default '' comment '备注',
    `status`        tinyint      not null default 0 comment '状态 0:待确认 1:已确认 2:已拒绝 3:已取消',
    `reject_reason` varchar(255) default '' comment '拒绝原因',
    `created_time`  datetime     default current_timestamp comment '创建时间',
    `updated_time`  datetime     default current_timestamp on update current_timestamp comment '更新时间',
    key `idx_tenant_id` (`tenant_id`),
    key `idx_landlord_id` (`landlord_id`),
    key `idx_house_tenant` (`house_id`, `tenant_id`)
) engine = innodb charset = utf8mb4 comment '预约看房';

create table `rent_house_report`
(
    `id`            bigint        not null auto_increment primary key comment 'id',
    `house_id`      bigint        not null comment '房源id',
    `reporter_id`   bigint        not null comment '举报人id',
    `landlord_id`   bigint        not null comment '房东id',
    `reason_type`   tinyint       not null comment '举报原因 1:虚假房源 2:价格不实 3:已出租 4:中介冒充房东 5:其他',
    `description`   varchar(512)  default '' comment '补充说明',
    `images`        varchar(2048) default '' comment '证据图片,JSON数组',
    `status`        tinyint       not null default 0 comment '状态 0:待处理 1:已下架房源 2:举报不成立',
    `handle_result` varchar(255)  default '' comment '处理说明',
    `handler_id`    bigint        default null comment '处理管理员id',
    `handle_time`   datetime      default null comment '处理时间',
    `created_time`  datetime      default current_timestamp comment '举报时间',
    key `idx_house_status` (`house_id`, `status`),
    key `idx_status` (`status`),
    key `idx_reporter_id` (`reporter_id`)
) engine = innodb charset = utf8mb4 comment '房源举报';

create table `rent_notification`
(
    `id`           bigint       not null auto_increment primary key comment 'id',
    `user_id`      bigint       not null comment '接收用户id',
    `type`         tinyint      not null comment '类型 1:房东认证 2:房源审核 3:预约看房 4:举报结果 5:房源被下架',
    `title`        varchar(64)  not null comment '标题',
    `content`      varchar(512) not null comment '内容',
    `biz_id`       bigint       default null comment '关联业务id',
    `is_read`      tinyint(1)   not null default 0 comment '是否已读',
    `created_time` datetime     default current_timestamp comment '创建时间',
    key `idx_user_read` (`user_id`, `is_read`)
) engine = innodb charset = utf8mb4 comment '站内通知';
