package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.LandlordApplyDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.LandlordApplyService;
import com.bx.implatform.vo.LandlordApplyVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "房东认证")
@RestController
@RequestMapping("/landlord")
@RequiredArgsConstructor
public class LandlordController {

    private final LandlordApplyService landlordApplyService;

    @RepeatSubmit
    @PostMapping("/apply")
    @Operation(summary = "提交房东认证申请", description = "提交房东认证申请,等待管理员审核")
    public Result apply(@Valid @RequestBody LandlordApplyDTO dto) {
        landlordApplyService.apply(dto);
        return ResultUtils.success();
    }

    @GetMapping("/apply/mine")
    @Operation(summary = "我的认证申请", description = "查询当前用户最近一次认证申请")
    public Result<LandlordApplyVO> findMyApply() {
        return ResultUtils.success(landlordApplyService.findMyApply());
    }

    @GetMapping("/admin/apply/list")
    @Operation(summary = "认证申请列表(管理员)", description = "分页查询房东认证申请")
    public Result<PageVO<LandlordApplyVO>> findApplies(@RequestParam(required = false) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(landlordApplyService.findApplies(status, pageNo, pageSize));
    }

    @RepeatSubmit
    @PostMapping("/admin/apply/review")
    @Operation(summary = "审核认证申请(管理员)", description = "通过后用户成为认证房东")
    public Result review(@Valid @RequestBody ReviewDTO dto) {
        landlordApplyService.review(dto);
        return ResultUtils.success();
    }
}
