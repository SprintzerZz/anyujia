package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "预约看房DTO")
public class AppointmentDTO {

    @NotNull(message = "房源id不能为空")
    @Schema(description = "房源id")
    private Long houseId;

    @NotNull(message = "看房时间不能为空")
    @Schema(description = "看房时间,毫秒时间戳")
    private Long appointTime;

    @NotNull(message = "联系电话不能为空")
    @Pattern(regexp = "^1\\d{10}$", message = "手机号格式不正确")
    @Schema(description = "联系电话")
    private String phone;

    @Length(max = 255, message = "备注不能超过255个字符")
    @Schema(description = "备注")
    private String remark;
}
