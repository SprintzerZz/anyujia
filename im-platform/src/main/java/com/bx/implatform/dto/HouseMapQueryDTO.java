package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
@Schema(description = "地图找房查询DTO,按可视区域查询")
public class HouseMapQueryDTO {

    @NotNull(message = "地图范围不能为空")
    @DecimalMin(value = "-180", message = "经度不正确")
    @DecimalMax(value = "180", message = "经度不正确")
    @Schema(description = "西南角经度")
    private Double minLng;

    @NotNull(message = "地图范围不能为空")
    @DecimalMin(value = "-180", message = "经度不正确")
    @DecimalMax(value = "180", message = "经度不正确")
    @Schema(description = "东北角经度")
    private Double maxLng;

    @NotNull(message = "地图范围不能为空")
    @DecimalMin(value = "-90", message = "纬度不正确")
    @DecimalMax(value = "90", message = "纬度不正确")
    @Schema(description = "西南角纬度")
    private Double minLat;

    @NotNull(message = "地图范围不能为空")
    @DecimalMin(value = "-90", message = "纬度不正确")
    @DecimalMax(value = "90", message = "纬度不正确")
    @Schema(description = "东北角纬度")
    private Double maxLat;

    @Schema(description = "出租方式 1:整租 2:合租")
    private Integer rentType;

    @Schema(description = "最低租金")
    private Integer minPrice;

    @Schema(description = "最高租金")
    private Integer maxPrice;

    @Schema(description = "室的数量,4表示4室及以上")
    private Integer rooms;
}
