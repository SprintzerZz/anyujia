package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

@Data
@Schema(description = "房东发起合同DTO")
public class ContractCreateDTO {

    @NotNull(message = "房源id不能为空")
    @Schema(description = "房源id")
    private Long houseId;

    @NotNull(message = "请选择租客")
    @Schema(description = "租客用户id")
    private Long tenantId;

    @NotNull(message = "月租金不能为空")
    @Min(value = 1, message = "月租金必须大于0")
    @Max(value = 1000000, message = "月租金过大")
    @Schema(description = "月租金(元)")
    private Integer rentPrice;

    @NotNull(message = "押金不能为空")
    @Min(value = 0, message = "押金不能小于0")
    @Max(value = 10000000, message = "押金过大")
    @Schema(description = "押金(元)")
    private Integer deposit;

    @NotBlank(message = "付款方式不能为空")
    @Length(max = 32, message = "付款方式不能超过32个字符")
    @Schema(description = "付款方式")
    private String payType;

    @NotBlank(message = "起租日期不能为空")
    @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2}", message = "起租日期格式应为yyyy-MM-dd")
    @Schema(description = "起租日期 yyyy-MM-dd")
    private String startDate;

    @NotBlank(message = "到期日期不能为空")
    @Pattern(regexp = "\\d{4}-\\d{2}-\\d{2}", message = "到期日期格式应为yyyy-MM-dd")
    @Schema(description = "到期日期 yyyy-MM-dd")
    private String endDate;

    @Length(max = 2000, message = "补充条款不能超过2000个字符")
    @Schema(description = "补充条款")
    private String terms;

    @NotBlank(message = "请先签名")
    @Length(max = 512, message = "签名图片地址过长")
    @Schema(description = "房东签名图片")
    private String signImage;
}
