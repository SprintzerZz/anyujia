package com.bx.implatform.controller;

import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.RentStatsService;
import com.bx.implatform.vo.RentStatsVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "租房管理统计")
@RestController
@RequestMapping("/rent/admin")
@RequiredArgsConstructor
public class RentStatsController {

    private final RentStatsService rentStatsService;

    @GetMapping("/stats")
    @Operation(summary = "业务统计", description = "管理员查看租房业务统计数据")
    public Result<RentStatsVO> stats() {
        return ResultUtils.success(rentStatsService.stats());
    }
}
