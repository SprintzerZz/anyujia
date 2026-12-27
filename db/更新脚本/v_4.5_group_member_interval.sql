-- P2: 多次反复进退群可见时间区间表，支持同一成员多段不连续历史区间裁剪与 skipRanges 合并
create table if not exists `im_group_member_interval`
(
    `id`        bigint   not null auto_increment primary key comment 'id',
    `group_id`  bigint   not null comment '群id',
    `user_id`   bigint   not null comment '用户id',
    `join_time` datetime not null comment '入群时间',
    `quit_time` datetime default null comment '退群时间(NULL表示当前仍在群中)',
    key `idx_group_user_join` (`group_id`, `user_id`, `join_time`),
    key `idx_user_group` (`user_id`, `group_id`)
) engine = innodb charset = utf8mb4 comment '群成员多次进退群可见时间区间';

-- 存量数据平滑回填（幂等执行，已存在记录不重复插入）
insert into `im_group_member_interval` (`group_id`, `user_id`, `join_time`, `quit_time`)
select m.`group_id`,
       m.`user_id`,
       coalesce(m.`created_time`, current_timestamp),
       case when m.`quit` = 1 then m.`quit_time` else null end
from `im_group_member` m
where not exists (
    select 1
    from `im_group_member_interval` i
    where i.`group_id` = m.`group_id`
      and i.`user_id` = m.`user_id`
);
