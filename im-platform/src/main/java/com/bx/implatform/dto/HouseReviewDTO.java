package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "租后评价DTO")
public class HouseReviewDTO {

    @NotNull(message = "合同id不能为空")
    @Schema(description = "已签署的合同id")
    private Long contractId;

    @NotNull(message = "请选择评分")
    @Min(value = 1, message = "评分为1-5分")
    @Max(value = 5, message = "评分为1-5分")
    @Schema(description = "评分 1-5")
    private Integer rating;

    @Length(max = 255, message = "标签不能超过255个字符")
    @Schema(description = "标签,逗号分隔")
    private String tags;

    @Length(max = 512, message = "评价内容不能超过512个字符")
    @Schema(description = "评价内容")
    private String content;
}
