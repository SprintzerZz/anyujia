package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;

@Data
@Schema(description = "地图房源标记VO")
public class HouseMapVO {

    @Schema(description = "房源id")
    private Long id;

    @Schema(description = "标题")
    private String title;

    @Schema(description = "封面图")
    private String coverImage;

    @Schema(description = "小区")
    private String community;

    @Schema(description = "户型")
    private String layout;

    @Schema(description = "面积")
    private BigDecimal area;

    @Schema(description = "出租方式")
    private Integer rentType;

    @Schema(description = "月租金")
    private Integer price;

    @Schema(description = "经度")
    private BigDecimal longitude;

    @Schema(description = "纬度")
    private BigDecimal latitude;
}
