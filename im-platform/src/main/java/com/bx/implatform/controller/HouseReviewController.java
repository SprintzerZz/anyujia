package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.HouseReviewDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.HouseReviewService;
import com.bx.implatform.vo.HouseReviewVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "租后评价")
@RestController
@RequestMapping("/review")
@RequiredArgsConstructor
public class HouseReviewController {

    private final HouseReviewService houseReviewService;

    @RepeatSubmit
    @PostMapping("/submit")
    @Operation(summary = "提交评价", description = "租客对已签署合同的房源进行评价")
    public Result submit(@Valid @RequestBody HouseReviewDTO dto) {
        houseReviewService.submit(dto);
        return ResultUtils.success();
    }

    @GetMapping("/house/{houseId}")
    @Operation(summary = "房源评价列表", description = "分页查询房源的租后评价")
    public Result<PageVO<HouseReviewVO>> findByHouse(@NotNull @PathVariable Long houseId,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseReviewService.findByHouse(houseId, pageNo, pageSize));
    }
}
