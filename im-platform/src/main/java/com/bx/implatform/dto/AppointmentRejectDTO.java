package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "拒绝预约DTO")
public class AppointmentRejectDTO {

    @NotNull(message = "预约id不能为空")
    @Schema(description = "预约id")
    private Long id;

    @NotBlank(message = "请填写拒绝原因")
    @Length(max = 255, message = "拒绝原因不能超过255个字符")
    @Schema(description = "拒绝原因")
    private String reason;
}
