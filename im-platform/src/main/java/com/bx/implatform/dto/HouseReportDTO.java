package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;
import org.hibernate.validator.constraints.Length;

import java.util.List;

@Data
@Schema(description = "举报房源DTO")
public class HouseReportDTO {

    @NotNull(message = "房源id不能为空")
    @Schema(description = "房源id")
    private Long houseId;

    @NotNull(message = "请选择举报原因")
    @Schema(description = "举报原因 1:虚假房源 2:价格不实 3:已出租 4:中介冒充房东 5:其他")
    private Integer reasonType;

    @Length(max = 512, message = "补充说明不能超过512个字符")
    @Schema(description = "补充说明")
    private String description;

    @Size(max = 3, message = "最多上传3张图片")
    @Schema(description = "证据图片")
    private List<@Length(max = 512, message = "图片地址过长") String> images;
}
