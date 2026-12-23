package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 消息序号闭区间 [start, end]，用于表达服务端确认允许跳过的合法缺口
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "消息序号区间（闭区间）")
public class SeqRangeVO {

    @Schema(description = "起始序号（含）")
    private Long start;

    @Schema(description = "结束序号（含）")
    private Long end;
}
