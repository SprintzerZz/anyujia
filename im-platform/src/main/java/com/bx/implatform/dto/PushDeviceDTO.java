package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
@Schema(description = "推送设备")
public class PushDeviceDTO {

    @NotBlank(message = "cid不可为空")
    @Size(max = 64, message = "cid长度不能超过64")
    @Schema(description = "uni-push 客户端标识(uni.getPushClientId 返回的 cid)")
    private String cid;

    @Size(max = 16, message = "平台标识长度不能超过16")
    @Schema(description = "设备平台 android/ios/harmony")
    private String platform;

}
