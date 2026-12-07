package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "租客签署合同DTO")
public class ContractSignDTO {

    @NotNull(message = "合同id不能为空")
    @Schema(description = "合同id")
    private Long id;

    @NotBlank(message = "请输入真实姓名")
    @Length(min = 2, max = 32, message = "姓名长度为2-32个字符")
    @Schema(description = "真实姓名")
    private String realName;

    @NotBlank(message = "请输入身份证号")
    @Pattern(regexp = "^\\d{17}[\\dXx]$", message = "身份证号格式不正确")
    @Schema(description = "身份证号")
    private String idCardNo;

    @NotBlank(message = "请输入手机号")
    @Pattern(regexp = "^1\\d{10}$", message = "手机号格式不正确")
    @Schema(description = "手机号")
    private String phone;

    @NotBlank(message = "请先签名")
    @Length(max = 512, message = "签名图片地址过长")
    @Schema(description = "租客签名图片")
    private String signImage;
}
