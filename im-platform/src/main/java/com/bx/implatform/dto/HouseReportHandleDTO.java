package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "处理举报DTO")
public class HouseReportHandleDTO {

    @NotNull(message = "举报id不能为空")
    @Schema(description = "举报id")
    private Long id;

    @NotNull(message = "处理结果不能为空")
    @Schema(description = "true:举报属实,下架房源 false:举报不成立")
    private Boolean offline;

    @NotBlank(message = "请填写处理说明")
    @Length(max = 255, message = "处理说明不能超过255个字符")
    @Schema(description = "处理说明")
    private String result;
}
