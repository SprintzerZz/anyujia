package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "房东认证申请DTO")
public class LandlordApplyDTO {

    @NotBlank(message = "真实姓名不能为空")
    @Length(max = 32, message = "姓名不能超过32个字符")
    @Schema(description = "真实姓名")
    private String realName;

    @NotBlank(message = "联系电话不能为空")
    @Pattern(regexp = "^1\\d{10}$", message = "手机号格式不正确")
    @Schema(description = "联系电话")
    private String phone;

    @NotBlank(message = "身份证号不能为空")
    @Pattern(regexp = "^\\d{17}[\\dXx]$", message = "身份证号格式不正确")
    @Schema(description = "身份证号")
    private String idCardNo;

    @NotBlank(message = "请上传房产证或租赁授权书")
    @Length(max = 512, message = "图片地址过长")
    @Schema(description = "房产证或租赁授权书图片")
    private String proofImage;
}
