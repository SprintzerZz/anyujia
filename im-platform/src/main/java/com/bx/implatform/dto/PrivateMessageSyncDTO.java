package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

@Data
@Schema(description = "私聊消息缺口补拉DTO")
public class PrivateMessageSyncDTO {

    @NotNull(message = "好友id不可为空")
    @Schema(description = "好友id")
    private Long friendId;

    @Min(value = 1, message = "起始序号必须大于0")
    @Schema(description = "补拉起始序号（含），为空时从有效同步起点开始")
    private Long fromSeqNo;

    @Min(value = 1, message = "结束序号必须大于0")
    @Schema(description = "补拉结束序号（含），为空时默认拉至服务端最大序号")
    private Long toSeqNo;

    @Min(value = 1, message = "单次拉取条数必须大于0")
    @Max(value = 100, message = "单次最多拉取100条消息")
    @Schema(description = "单次扫描的最大序号跨度（默认100，最大100）")
    private Integer limit;

    @Schema(description = "是否计算并返回当前用户有效同步起点")
    private Boolean includeBaseline;
}
