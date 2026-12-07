package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 预约看房
 */
@Data
@TableName("rent_appointment")
public class Appointment {

    @TableId
    private Long id;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 租客id
     */
    private Long tenantId;

    /**
     * 房东id
     */
    private Long landlordId;

    /**
     * 看房时间
     */
    private Date appointTime;

    /**
     * 租客联系电话
     */
    private String phone;

    /**
     * 备注
     */
    private String remark;

    /**
     * 状态 AppointmentStatus
     */
    private Integer status;

    /**
     * 拒绝原因
     */
    private String rejectReason;

    /**
     * 创建时间
     */
    private Date createdTime;

    /**
     * 更新时间
     */
    private Date updatedTime;

}
