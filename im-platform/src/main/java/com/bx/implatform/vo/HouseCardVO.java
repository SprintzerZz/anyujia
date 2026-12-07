package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;

/**
 * Serialized as the content of a HOUSE_CARD private message; the client re-loads the house by id on click.
 */
@Data
@Schema(description = "房源卡片消息内容")
public class HouseCardVO {

    @Schema(description = "房源id")
    private Long houseId;

    @Schema(description = "标题")
    private String title;

    @Schema(description = "封面图")
    private String coverImage;

    @Schema(description = "月租金(元)")
    private Integer price;

    @Schema(description = "出租方式 1:整租 2:合租")
    private Integer rentType;

    @Schema(description = "户型描述,如:2室1厅1卫")
    private String layout;

    @Schema(description = "面积(平方米)")
    private BigDecimal area;

    @Schema(description = "区县")
    private String district;

    @Schema(description = "小区")
    private String community;
}
