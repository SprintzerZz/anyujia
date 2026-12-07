package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.HouseReportDTO;
import com.bx.implatform.dto.HouseReportHandleDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.HouseReportService;
import com.bx.implatform.vo.HouseReportVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "房源举报")
@RestController
@RequestMapping("/report")
@RequiredArgsConstructor
public class HouseReportController {

    private final HouseReportService houseReportService;

    @RepeatSubmit
    @PostMapping("/submit")
    @Operation(summary = "举报房源", description = "举报虚假或违规房源")
    public Result submit(@Valid @RequestBody HouseReportDTO dto) {
        houseReportService.submit(dto);
        return ResultUtils.success();
    }

    @GetMapping("/admin/list")
    @Operation(summary = "举报列表(管理员)", description = "分页查询举报")
    public Result<PageVO<HouseReportVO>> findForAdmin(@RequestParam(required = false) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseReportService.findForAdmin(status, pageNo, pageSize));
    }

    @RepeatSubmit
    @PostMapping("/admin/handle")
    @Operation(summary = "处理举报(管理员)", description = "举报属实下架房源,或驳回举报")
    public Result handle(@Valid @RequestBody HouseReportHandleDTO dto) {
        houseReportService.handle(dto);
        return ResultUtils.success();
    }
}
