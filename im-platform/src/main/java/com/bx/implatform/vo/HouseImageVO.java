package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "房源图片VO")
public class HouseImageVO {

    @Schema(description = "原图")
    private String url;

    @Schema(description = "缩略图")
    private String thumbUrl;
}
