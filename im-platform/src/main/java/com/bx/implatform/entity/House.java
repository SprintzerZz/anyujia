package com.bx.implatform.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 房源
 */
@Data
@TableName("rent_house")
public class House {

    @TableId
    private Long id;

    /**
     * 房东用户id
     */
    private Long landlordId;

    /**
     * 省份
     */
    private String province;

    /**
     * 标题
     */
    private String title;

    /**
     * 城市
     */
    private String city;

    /**
     * 区县
     */
    private String district;

    /**
     * 小区
     */
    private String community;

    /**
     * 详细地址
     */
    private String address;

    /**
     * 经度(GCJ-02)
     */
    private BigDecimal longitude;

    /**
     * 纬度(GCJ-02)
     */
    private BigDecimal latitude;

    /**
     * 出租方式 RentType
     */
    private Integer rentType;

    /**
     * 室
     */
    private Integer rooms;

    /**
     * 厅
     */
    private Integer halls;

    /**
     * 卫
     */
    private Integer baths;

    /**
     * 面积(平方米)
     */
    private BigDecimal area;

    /**
     * 楼层描述
     */
    private String floor;

    /**
     * 朝向
     */
    private String orientation;

    /**
     * 月租金(元)
     */
    private Integer price;

    /**
     * 付款方式
     */
    private String payType;

    /**
     * 配套设施,逗号分隔
     */
    private String facilities;

    /**
     * 房源描述
     */
    private String description;

    /**
     * 封面图(缩略图)
     */
    private String coverImage;

    /**
     * 状态 HouseStatus
     */
    private Integer status;

    /**
     * 驳回原因
     */
    private String rejectReason;

    /**
     * 浏览次数
     */
    private Integer viewCount;

    /**
     * 是否删除
     */
    private Boolean deleted;

    /**
     * 创建时间
     */
    private Date createdTime;

    /**
     * 更新时间
     */
    private Date updatedTime;

}
