package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

@Data
@Schema(description = "房源查询DTO")
public class HouseQueryDTO {

    @Schema(description = "关键词,匹配标题/小区")
    private String keyword;

    @Schema(description = "省份")
    private String province;

    @Schema(description = "城市")
    private String city;

    @Schema(description = "区县")
    private String district;

    @Schema(description = "出租方式 1:整租 2:合租")
    private Integer rentType;

    @Schema(description = "最低租金")
    private Integer minPrice;

    @Schema(description = "最高租金")
    private Integer maxPrice;

    @Schema(description = "室的数量,4表示4室及以上")
    private Integer rooms;

    @Schema(description = "排序 0:最新发布 1:租金从低到高 2:租金从高到低 3:距离最近")
    private Integer sort = 0;

    @DecimalMin(value = "-180", message = "经度不正确")
    @DecimalMax(value = "180", message = "经度不正确")
    @Schema(description = "当前位置经度(GCJ-02),按距离排序时必填")
    private Double longitude;

    @DecimalMin(value = "-90", message = "纬度不正确")
    @DecimalMax(value = "90", message = "纬度不正确")
    @Schema(description = "当前位置纬度(GCJ-02),按距离排序时必填")
    private Double latitude;

    @Min(value = 1, message = "搜索半径至少1公里")
    @Max(value = 50, message = "搜索半径不能超过50公里")
    @Schema(description = "按距离排序时的搜索半径(公里),默认10")
    private Integer radiusKm = 10;

    @Min(value = 1, message = "页码从1开始")
    @Schema(description = "页码")
    private Long pageNo = 1L;

    @Min(value = 1, message = "每页条数至少为1")
    @Max(value = 50, message = "每页条数不能超过50")
    @Schema(description = "每页条数")
    private Long pageSize = 10L;
}
