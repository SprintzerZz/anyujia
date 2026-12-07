package com.bx.implatform.vo;

import com.bx.imcommon.serializer.DateToLongSerializer;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

@Data
@Schema(description = "房源VO")
public class HouseVO {

    @Schema(description = "房源id")
    private Long id;

    @Schema(description = "房东用户id")
    private Long landlordId;

    @Schema(description = "房东昵称")
    private String landlordNickName;

    @Schema(description = "房东头像")
    private String landlordHeadImage;

    @Schema(description = "标题")
    private String title;

    @Schema(description = "省份")
    private String province;

    @Schema(description = "城市")
    private String city;

    @Schema(description = "区县")
    private String district;

    @Schema(description = "小区")
    private String community;

    @Schema(description = "详细地址")
    private String address;

    @Schema(description = "经度")
    private BigDecimal longitude;

    @Schema(description = "纬度")
    private BigDecimal latitude;

    @Schema(description = "与查询位置的距离(米),仅按距离排序时返回")
    private Integer distance;

    @Schema(description = "出租方式 1:整租 2:合租")
    private Integer rentType;

    @Schema(description = "室")
    private Integer rooms;

    @Schema(description = "厅")
    private Integer halls;

    @Schema(description = "卫")
    private Integer baths;

    @Schema(description = "面积(平方米)")
    private BigDecimal area;

    @Schema(description = "楼层描述")
    private String floor;

    @Schema(description = "朝向")
    private String orientation;

    @Schema(description = "月租金(元)")
    private Integer price;

    @Schema(description = "付款方式")
    private String payType;

    @Schema(description = "配套设施,逗号分隔")
    private String facilities;

    @Schema(description = "房源描述")
    private String description;

    @Schema(description = "封面图")
    private String coverImage;

    @Schema(description = "状态 0:待审核 1:已上架 2:已驳回 3:已下架")
    private Integer status;

    @Schema(description = "驳回原因")
    private String rejectReason;

    @Schema(description = "浏览次数")
    private Integer viewCount;

    @Schema(description = "发布时间")
    @JsonSerialize(using = DateToLongSerializer.class)
    private Date createdTime;

    @Schema(description = "当前用户是否已收藏,仅详情返回")
    private Boolean favorited;

    @Schema(description = "房源平均评分,仅详情返回")
    private Double ratingAvg;

    @Schema(description = "房源评价数,仅详情返回")
    private Long reviewCount;

    @Schema(description = "房东平均评分,仅详情返回")
    private Double landlordRatingAvg;

    @Schema(description = "房东评价数,仅详情返回")
    private Long landlordReviewCount;

    @Schema(description = "房源图片,仅详情返回")
    private List<HouseImageVO> images;
}
