package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "审核DTO")
public class ReviewDTO {

    @NotNull(message = "id不能为空")
    @Schema(description = "房源id或申请id")
    private Long id;

    @NotNull(message = "审核结果不能为空")
    @Schema(description = "是否通过")
    private Boolean approved;

    @Length(max = 255, message = "驳回原因不能超过255个字符")
    @Schema(description = "驳回原因,驳回时必填")
    private String reason;
}
