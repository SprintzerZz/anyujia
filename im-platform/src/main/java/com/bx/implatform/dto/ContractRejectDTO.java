package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "租客拒签合同DTO")
public class ContractRejectDTO {

    @NotNull(message = "合同id不能为空")
    @Schema(description = "合同id")
    private Long id;

    @NotBlank(message = "请填写拒绝原因")
    @Length(max = 255, message = "拒绝原因不能超过255个字符")
    @Schema(description = "拒绝原因")
    private String reason;
}
