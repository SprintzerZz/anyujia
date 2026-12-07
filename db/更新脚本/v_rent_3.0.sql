-- 租房业务第三期：地图找房(经纬度)、电子合同、租后评价

ALTER TABLE `rent_house`
    ADD COLUMN `longitude` decimal(10, 6) DEFAULT NULL COMMENT '经度(GCJ-02)' AFTER `address`,
    ADD COLUMN `latitude`  decimal(10, 6) DEFAULT NULL COMMENT '纬度(GCJ-02)' AFTER `longitude`,
    ADD KEY `idx_lat_lng` (`latitude`, `longitude`);

ALTER TABLE `rent_notification`
    MODIFY COLUMN `type` tinyint NOT NULL COMMENT '类型 1:房东认证 2:房源审核 3:预约看房 4:举报结果 5:房源被下架 6:电子合同 7:租后评价';

create table `rent_contract`
(
    `id`                bigint        not null auto_increment primary key comment 'id',
    `contract_no`       varchar(32)   not null comment '合同编号',
    `house_id`          bigint        not null comment '房源id',
    `landlord_id`       bigint        not null comment '房东id',
    `tenant_id`         bigint        not null comment '租客id',
    `house_address`     varchar(512)  not null comment '房屋地址(签约时快照)',
    `house_layout`      varchar(64)   not null comment '户型面积(签约时快照)',
    `rent_price`        int           not null comment '月租金(元)',
    `deposit`           int           not null comment '押金(元)',
    `pay_type`          varchar(32)   not null comment '付款方式',
    `start_date`        date          not null comment '起租日期',
    `end_date`          date          not null comment '到期日期',
    `terms`             varchar(2048) default '' comment '补充条款',
    `landlord_name`     varchar(32)   not null comment '房东真实姓名',
    `landlord_id_card`  varchar(32)   not null comment '房东身份证号',
    `landlord_phone`    varchar(20)   not null comment '房东电话',
    `landlord_sign_url` varchar(512)  not null comment '房东签名图片',
    `tenant_name`       varchar(32)   default '' comment '租客真实姓名',
    `tenant_id_card`    varchar(32)   default '' comment '租客身份证号',
    `tenant_phone`      varchar(20)   default '' comment '租客电话',
    `tenant_sign_url`   varchar(512)  default '' comment '租客签名图片',
    `pdf_key`           varchar(512)  default '' comment '合同PDF在对象存储中的key,仅通过鉴权接口下载',
    `status`            tinyint       not null default 0 comment '状态 0:待租客签署 1:已签署 2:租客已拒绝 3:房东已撤销',
    `reject_reason`     varchar(255)  default '' comment '拒绝原因',
    `signed_time`       datetime      default null comment '签署完成时间',
    `created_time`      datetime      default current_timestamp comment '创建时间',
    `updated_time`      datetime      default current_timestamp on update current_timestamp comment '更新时间',
    unique key `idx_contract_no` (`contract_no`),
    key `idx_landlord_id` (`landlord_id`),
    key `idx_tenant_id` (`tenant_id`),
    key `idx_house_tenant` (`house_id`, `tenant_id`)
) engine = innodb charset = utf8mb4 comment '电子租赁合同';

create table `rent_house_review`
(
    `id`           bigint       not null auto_increment primary key comment 'id',
    `contract_id`  bigint       not null comment '合同id',
    `house_id`     bigint       not null comment '房源id',
    `landlord_id`  bigint       not null comment '房东id',
    `tenant_id`    bigint       not null comment '租客id',
    `rating`       tinyint      not null comment '评分 1-5',
    `tags`         varchar(255) default '' comment '标签,逗号分隔',
    `content`      varchar(512) default '' comment '评价内容',
    `created_time` datetime     default current_timestamp comment '评价时间',
    unique key `idx_contract_id` (`contract_id`),
    key `idx_house_id` (`house_id`),
    key `idx_landlord_id` (`landlord_id`)
) engine = innodb charset = utf8mb4 comment '租后评价';
