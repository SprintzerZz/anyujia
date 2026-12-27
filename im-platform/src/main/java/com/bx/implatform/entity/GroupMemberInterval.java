package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 群成员多次进退群可见时间区间：每次入群开启一条 [joinTime, null]，退群/被移出/解散时闭合为 [joinTime, quitTime]
 */
@Data
@TableName("im_group_member_interval")
public class GroupMemberInterval {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long groupId;

    private Long userId;

    private Date joinTime;

    /** NULL 表示当前仍在群中 */
    private Date quitTime;
}
