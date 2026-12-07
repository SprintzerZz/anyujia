package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "房源图片DTO")
public class HouseImageDTO {

    @NotBlank(message = "图片地址不能为空")
    @Length(max = 512, message = "图片地址过长")
    @Schema(description = "原图")
    private String url;

    @NotBlank(message = "缩略图地址不能为空")
    @Length(max = 512, message = "缩略图地址过长")
    @Schema(description = "缩略图")
    private String thumbUrl;
}
