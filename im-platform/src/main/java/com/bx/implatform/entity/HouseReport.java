package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 房源举报
 */
@Data
@TableName("rent_house_report")
public class HouseReport {

    @TableId
    private Long id;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 举报人id
     */
    private Long reporterId;

    /**
     * 房东id
     */
    private Long landlordId;

    /**
     * 举报原因 ReportReason
     */
    private Integer reasonType;

    /**
     * 补充说明
     */
    private String description;

    /**
     * 证据图片,JSON数组
     */
    private String images;

    /**
     * 状态 ReportStatus
     */
    private Integer status;

    /**
     * 处理说明
     */
    private String handleResult;

    /**
     * 处理管理员id
     */
    private Long handlerId;

    /**
     * 处理时间
     */
    private Date handleTime;

    /**
     * 举报时间
     */
    private Date createdTime;

}
