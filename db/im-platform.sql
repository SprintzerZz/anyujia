create table `im_user`
(
    `id`               bigint       not null auto_increment primary key comment 'id',
    `user_name`        varchar(255) not null comment '用户名',
    `nick_name`        varchar(255) not null comment '用户昵称',
    `head_image`       varchar(255)  default '' comment '用户头像',
    `head_image_thumb` varchar(255)  default '' comment '用户头像缩略图',
    `password`         varchar(255) not null comment '密码',
    `sex`              tinyint       default 0 comment '性别 0:男 1:女',
    `is_banned`        tinyint(1) default 0 comment '是否被封禁 0:否 1:是',
    `reason`           varchar(255)  default '' comment '被封禁原因',
    `type`             smallint      default 1 comment '用户类型 1:普通用户 2:审核账户',
    `signature`        varchar(1024) default '' comment '个性签名',
    `last_login_time`  datetime      default null comment '最后登录时间',
    `created_time`     datetime      default current_timestamp comment '创建时间',
    unique key `idx_user_name` (user_name),
    key                `idx_nick_name` (nick_name)
) engine = innodb charset = utf8mb4 comment '用户';

create table `im_friend`
(
    `id`                bigint       not null auto_increment primary key comment 'id',
    `user_id`           bigint       not null comment '用户id',
    `friend_id`         bigint       not null comment '好友id',
    `friend_nick_name`  varchar(255) not null comment '好友昵称',
    `friend_head_image` varchar(255) default '' comment '好友头像',
    `is_dnd`            tinyint      default 0 comment '免打扰标识(do not disturb)  0:关闭   1:开启',
    `is_top`            tinyint(1)   default 0 comment '是否置顶会话',
    `deleted`           tinyint      default 0 comment '删除标识  0：正常   1：已删除',
    `created_time`      datetime     default current_timestamp comment '创建时间',
    `version`           BIGINT       default 0 comment '版本号',
    UNIQUE KEY `idx_user_friend_id` (`user_id`, `friend_id`),
    key                 `idx_friend_id` (`friend_id`)
) engine = innodb charset = utf8mb4 comment '好友';

create table `im_private_message`
(
    `id`        bigint      not null auto_increment primary key comment 'id',
    `local_id`  varchar(32) comment '业务id,由前端生成',
    `seq_no`    int         not null comment '序列号,单个会话消息的序号连续递增',
    `send_id`   bigint      not null comment '发送用户id',
    `recv_id`   bigint      not null comment '接收用户id',
    `conv_key`  varchar(64) not null comment '会话key，格式:userId1_userId2',
    `content`   text character set utf8mb4 comment '发送内容',
    `type`      tinyint     not null comment '消息类型 0:文字 1:图片 2:文件 3:语音 4:视频 21:提示',
    `status`       tinyint     not null comment '状态 0:未读 1:已发送 2:撤回 3:已读',
    `send_time`    datetime(3) default current_timestamp(3) comment '发送时间',
    `ref_house_id` bigint      default null comment '关联房源id(可选,用于同一房东多套房聊天上下文隔离)',
    key            `idx_conv_key_seq_no`(`conv_key`,`seq_no`),
    key            `idx_conv_ref_house`(`conv_key`,`ref_house_id`,`seq_no`),
    key            `idx_private_conv_send_local`(`conv_key`,`send_id`,`local_id`),
    key            `idx_send_recv_id` (`send_id`, `recv_id`,`id`),
    key         `idx_recv_id_id` (`recv_id`, `id`),
    key         `idx_send_id_id` (`send_id`, `id`),
    key         `idx_send_time` (`send_time`)
) engine = innodb charset = utf8mb4 comment '私聊消息';

-- 超过保留期的私聊消息归档表(结构与主表一致)
create table `im_private_message_archive` like `im_private_message`;

create table `im_group`
(
    `id`               bigint       not null auto_increment primary key comment 'id',
    `name`             varchar(255) not null comment '群名字',
    `owner_id`         bigint       not null comment '群主id',
    `head_image`       varchar(255)  default '' comment '群头像',
    `head_image_thumb` varchar(255)  default '' comment '群头像缩略图',
    `notice`           varchar(1024) default '' comment '群公告',
    `is_banned`        tinyint(1) default 0 comment '是否被封禁 0:否 1:是',
    `reason`           varchar(255)  default '' comment '被封禁原因',
    `dissolve`         tinyint(1) default 0 comment '是否已解散',
    `created_time`     datetime      default current_timestamp comment '创建时间'
) engine = innodb charset = utf8mb4 comment '群';

create table `im_group_member`
(
    `id`                bigint not null auto_increment primary key comment 'id',
    `group_id`          bigint not null comment '群id',
    `user_id`           bigint not null comment '用户id',
    `user_nick_name`    varchar(255) default '' comment '用户昵称',
    `remark_nick_name`  varchar(255) default '' comment '显示昵称备注',
    `head_image`        varchar(255) default '' comment '用户头像',
    `remark_group_name` varchar(255) default '' comment '显示群名备注',
    `is_dnd`            tinyint(1) comment '免打扰标识(do not disturb)  0:关闭   1:开启',
    `is_top`            tinyint(1) default 0 comment '是否置顶会话',
    `quit`              tinyint(1) default 0 comment '是否已退出',
    `quit_time`         datetime     default null comment '退出时间',
    `created_time`      datetime     default current_timestamp comment '创建时间',
    `version`           bigint       default 0 comment '版本号',
    key                 `idx_group_user_id` (`group_id`, `user_id`),
    key                 `idx_user_id` (`user_id`)
) engine = innodb charset = utf8mb4 comment '群成员';

create table `im_group_message`
(
    `id`             bigint  not null auto_increment primary key comment 'id',
    `local_id`       varchar(32) comment '业务id,由前端生成',
    `group_id`       bigint  not null comment '群id',
    `seq_no`         int     not null comment '序列号,单个会话消息的序号连续递增',
    `send_id`        bigint  not null comment '发送用户id',
    `send_nick_name` varchar(255) default '' comment '发送用户昵称',
    `content`        text character set utf8mb4 comment '发送内容',
    `at_user_ids`    varchar(1024) comment '被@的用户id列表，逗号分隔',
    `receipt`        tinyint(1) default 0 comment '是否回执消息',
    `receipt_ok`     tinyint(1) default 0 comment '回执消息是否完成',
    `type`           tinyint not null comment '消息类型 0:文字 1:图片 2:文件 3:语音 4:视频 21:提示',
    `status`         tinyint      default 0 comment '状态 0:未发出  2:撤回 ',
    `send_time`      datetime(3) default current_timestamp(3) comment '发送时间',
    key              `idx_group_id_seq_no` (`group_id`,`seq_no`),
    key              `idx_send_time` (`send_time`)
) engine = innodb charset = utf8mb4 comment '群消息';

-- 超过保留期的群聊消息归档表(结构与主表一致)
create table `im_group_message_archive` like `im_group_message`;

create table `im_sensitive_word`
(
    `id`          bigint      not null auto_increment primary key comment 'id',
    `content`     varchar(64) not null comment '敏感词内容',
    `enabled`     tinyint(1) default 0 comment '是否启用 0:未启用 1:启用',
    `creator`     bigint   default null comment '创建者',
    `create_time` datetime default current_timestamp comment '创建时间'
) engine = innodb charset = utf8mb4 comment '敏感词';

create table `im_file_info`
(
    `id`              bigint       not null auto_increment primary key comment 'id',
    `file_name`       varchar(255) not null comment '文件名',
    `file_path`       varchar(255) not null comment '文件地址',
    `file_size`       integer      not null comment '文件大小',
    `file_type`       tinyint      not null comment '0:普通文件 1:图片 2:视频',
    `compressed_path` varchar(255) default null comment '压缩文件路径',
    `cover_path`      varchar(255) default null comment '封面文件路径，仅视频文件有效',
    `upload_time`     datetime     default current_timestamp comment '上传时间',
    `is_permanent`    tinyint(1) default 0 comment '是否永久文件',
    `md5`             varchar(64)  not null comment '文件md5',
    key               `idx_md5` (md5)
) engine = innodb charset = utf8mb4 comment '文件';

create table `im_message_deletion`
(
    `id`          bigint  not null auto_increment primary key comment 'id',
    `user_id`     bigint  not null comment '用户id',
    `chat_type`   tinyint not null comment '会话类型 1:私聊 2:群聊',
    `chat_id`     bigint  not null comment '好友id、群聊id',
    `message_id`  bigint(20) comment '消息id',
    `delete_type` tinyint not null comment '删除类型 1:按消息删除 2:按会话删除',
    `delete_time` datetime default current_timestamp comment '消息删除时间',
    key           `idx_user_id` (`user_id`)
) engine = innodb charset = utf8mb4 comment '消息删除记录';

create table `im_user_blacklist`
(
    `id`            bigint not null auto_increment primary key comment 'id',
    `user_id`       bigint not null comment '用户id',
    `black_user_id` bigint not null comment '被拉黑的用户id',
    `created_time`  datetime default current_timestamp comment '拉黑时间',
    unique key `uk_user_black` (`user_id`, `black_user_id`)
) engine = innodb charset = utf8mb4 comment '用户黑名单';

create table `im_user_push_device`
(
    `id`          bigint      not null auto_increment primary key comment 'id',
    `user_id`     bigint      not null comment '用户id',
    `cid`         varchar(64) not null comment 'uni-push 客户端标识',
    `platform`    varchar(16) comment '设备平台 android/ios/harmony',
    `update_time` datetime default current_timestamp comment '最后绑定时间',
    unique key `uk_cid` (`cid`),
    key `idx_user_id` (`user_id`)
) engine = innodb charset = utf8mb4 comment '用户推送设备';

create table `im_group_read_position`
(
    `group_id`      bigint   not null comment '群id',
    `user_id`       bigint   not null comment '用户id',
    `max_readed_id` bigint   not null default 0 comment '已读最大群消息id',
    `update_time`   datetime not null default current_timestamp on update current_timestamp comment '更新时间',
    primary key (`group_id`, `user_id`),
    key `idx_user_id` (`user_id`)
) engine = innodb charset = utf8mb4 comment '群聊已读游标';

create table `im_group_member_interval`
(
    `id`        bigint   not null auto_increment primary key comment 'id',
    `group_id`  bigint   not null comment '群id',
    `user_id`   bigint   not null comment '用户id',
    `join_time` datetime not null comment '入群时间',
    `quit_time` datetime default null comment '退群时间(NULL表示当前仍在群中)',
    key `idx_group_user_join` (`group_id`, `user_id`, `join_time`),
    key `idx_user_group` (`user_id`, `group_id`)
) engine = innodb charset = utf8mb4 comment '群成员多次进退群可见时间区间';

create table if not exists `open_webhook_outbox`
(
    `id`            bigint       not null auto_increment primary key,
    `event_id`      varchar(64)  not null,
    `client_id`     varchar(64)  not null,
    `conv_key`      varchar(64)  not null default '' comment '会话/聚合保序键',
    `user_id`       bigint       not null,
    `event_type`    varchar(48)  not null,
    `payload_json`  text         not null,
    `status`        tinyint      not null default 0 comment '0待发 1已发 2失败死信 3投递中',
    `retry_count`   int          not null default 0,
    `next_retry_at` datetime     not null default current_timestamp,
    `claim_token`   varchar(64)  not null default '' comment '多实例抢占令牌',
    `lease_until`   datetime     default null comment '投递租约截止时间',
    `last_error`    varchar(512) default '',
    `created_time`  datetime     not null default current_timestamp,
    `updated_time`  datetime     not null default current_timestamp on update current_timestamp,
    unique key `uk_open_webhook_event` (`event_id`),
    key `idx_open_webhook_pending` (`status`, `next_retry_at`, `id`),
    key `idx_open_webhook_lease` (`status`, `lease_until`, `id`),
    key `idx_open_webhook_client_conv_status` (`client_id`, `conv_key`, `status`, `id`)
) engine = innodb charset = utf8mb4 comment '事务 Outbox（供内部业务事件与开放平台签名 Webhook 共用）';