package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 租后评价,每份已签署合同只能评价一次
 */
@Data
@TableName("rent_house_review")
public class HouseReview {

    @TableId
    private Long id;

    /**
     * 合同id
     */
    private Long contractId;

    /**
     * 房源id
     */
    private Long houseId;

    /**
     * 房东id
     */
    private Long landlordId;

    /**
     * 租客id
     */
    private Long tenantId;

    /**
     * 评分 1-5
     */
    private Integer rating;

    /**
     * 标签,逗号分隔
     */
    private String tags;

    /**
     * 评价内容
     */
    private String content;

    /**
     * 评价时间
     */
    private Date createdTime;
}
