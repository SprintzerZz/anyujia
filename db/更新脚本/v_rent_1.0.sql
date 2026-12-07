-- 租房业务第一期：用户角色、房东认证、房源、房源咨询

ALTER TABLE `im_user` ADD COLUMN `is_landlord` tinyint(1) NOT NULL DEFAULT 0 COMMENT '是否认证房东 0:否 1:是';
ALTER TABLE `im_user` ADD COLUMN `is_admin` tinyint(1) NOT NULL DEFAULT 0 COMMENT '是否管理员 0:否 1:是';

create table `rent_landlord_apply`
(
    `id`            bigint       not null auto_increment primary key comment 'id',
    `user_id`       bigint       not null comment '申请用户id',
    `real_name`     varchar(32)  not null comment '真实姓名',
    `phone`         varchar(20)  not null comment '联系电话',
    `id_card_no`    varchar(32)  not null comment '身份证号',
    `proof_image`   varchar(512) not null comment '房产证或租赁授权书图片',
    `status`        tinyint      not null default 0 comment '状态 0:待审核 1:已通过 2:已驳回',
    `reject_reason` varchar(255) default '' comment '驳回原因',
    `reviewer_id`   bigint       default null comment '审核管理员id',
    `review_time`   datetime     default null comment '审核时间',
    `created_time`  datetime     default current_timestamp comment '申请时间',
    key `idx_user_id` (`user_id`),
    key `idx_status` (`status`)
) engine = innodb charset = utf8mb4 comment '房东认证申请';

create table `rent_house`
(
    `id`            bigint        not null auto_increment primary key comment 'id',
    `landlord_id`   bigint        not null comment '房东用户id',
    `title`         varchar(64)   not null comment '标题',
    `city`          varchar(32)   not null comment '城市',
    `district`      varchar(32)   not null comment '区县',
    `community`     varchar(64)   not null comment '小区',
    `address`       varchar(255)  default '' comment '详细地址',
    `rent_type`     tinyint       not null comment '出租方式 1:整租 2:合租',
    `rooms`         tinyint       not null default 1 comment '室',
    `halls`         tinyint       not null default 0 comment '厅',
    `baths`         tinyint       not null default 1 comment '卫',
    `area`          decimal(8, 2) not null comment '面积(平方米)',
    `floor`         varchar(32)   default '' comment '楼层描述',
    `orientation`   varchar(16)   default '' comment '朝向',
    `price`         int           not null comment '月租金(元)',
    `pay_type`      varchar(32)   default '' comment '付款方式,如:押一付三',
    `facilities`    varchar(255)  default '' comment '配套设施,逗号分隔',
    `description`   varchar(2048) default '' comment '房源描述',
    `cover_image`   varchar(512)  default '' comment '封面图(缩略图)',
    `status`        tinyint       not null default 0 comment '状态 0:待审核 1:已上架 2:已驳回 3:已下架',
    `reject_reason` varchar(255)  default '' comment '驳回原因',
    `view_count`    int           not null default 0 comment '浏览次数',
    `deleted`       tinyint(1)    not null default 0 comment '是否删除',
    `created_time`  datetime      default current_timestamp comment '创建时间',
    `updated_time`  datetime      default current_timestamp on update current_timestamp comment '更新时间',
    key `idx_status_city_price` (`status`, `city`, `price`),
    key `idx_landlord_id` (`landlord_id`)
) engine = innodb charset = utf8mb4 comment '房源';

create table `rent_house_image`
(
    `id`        bigint       not null auto_increment primary key comment 'id',
    `house_id`  bigint       not null comment '房源id',
    `url`       varchar(512) not null comment '原图',
    `thumb_url` varchar(512) not null comment '缩略图',
    `sort`      int          not null default 0 comment '排序',
    key `idx_house_id` (`house_id`)
) engine = innodb charset = utf8mb4 comment '房源图片';

create table `rent_house_consult`
(
    `id`                bigint   not null auto_increment primary key comment 'id',
    `house_id`          bigint   not null comment '房源id',
    `tenant_id`         bigint   not null comment '咨询的租客id',
    `landlord_id`       bigint   not null comment '房东id',
    `created_time`      datetime default current_timestamp comment '首次咨询时间',
    `last_consult_time` datetime default current_timestamp comment '最近咨询时间',
    unique key `idx_house_tenant` (`house_id`, `tenant_id`),
    key `idx_landlord_id` (`landlord_id`)
) engine = innodb charset = utf8mb4 comment '房源咨询记录';

-- 指定管理员示例：update im_user set is_admin = 1 where user_name = 'admin';
