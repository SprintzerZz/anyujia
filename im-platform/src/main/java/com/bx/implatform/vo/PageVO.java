package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "分页结果")
public class PageVO<T> {

    @Schema(description = "总条数")
    private Long total;

    @Schema(description = "当前页数据")
    private List<T> records;
}
