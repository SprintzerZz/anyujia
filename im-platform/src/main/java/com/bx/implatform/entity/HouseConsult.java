package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 房源咨询记录
 */
@Data
@TableName("rent_house_consult")
public class HouseConsult {

    @TableId
    private Long id;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 咨询的租客id
     */
    private Long tenantId;

    /**
     * 房东id
     */
    private Long landlordId;

    /**
     * 首次咨询时间
     */
    private Date createdTime;

    /**
     * 最近咨询时间
     */
    private Date lastConsultTime;

}
