package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "评分统计")
public class RatingStatVO {

    @Schema(description = "评价数")
    private Long count;

    @Schema(description = "平均分,无评价时为0")
    private Double avg;
}
