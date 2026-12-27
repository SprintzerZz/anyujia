package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.AppointmentDTO;
import com.bx.implatform.dto.AppointmentRejectDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.AppointmentService;
import com.bx.implatform.vo.AppointmentVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "预约看房")
@RestController
@RequestMapping("/appointment")
@RequiredArgsConstructor
public class AppointmentController {

    private final AppointmentService appointmentService;

    @RepeatSubmit
    @PostMapping("/create")
    @Operation(summary = "预约看房", description = "租客预约看房,房东确认后生效")
    public Result<AppointmentVO> create(@Valid @RequestBody AppointmentDTO dto) {
        return ResultUtils.success(appointmentService.create(dto));
    }

    @RepeatSubmit(interval = 2000)
    @PutMapping("/confirm/{id}")
    @Operation(summary = "确认预约", description = "房东确认看房预约")
    public Result confirm(@NotNull @PathVariable Long id) {
        appointmentService.confirm(id);
        return ResultUtils.success();
    }

    @RepeatSubmit(interval = 2000)
    @PutMapping("/reject")
    @Operation(summary = "拒绝预约", description = "房东拒绝看房预约")
    public Result reject(@Valid @RequestBody AppointmentRejectDTO dto) {
        appointmentService.reject(dto);
        return ResultUtils.success();
    }

    @RepeatSubmit(interval = 2000)
    @PutMapping("/cancel/{id}")
    @Operation(summary = "取消预约", description = "租客取消看房预约")
    public Result cancel(@NotNull @PathVariable Long id) {
        appointmentService.cancel(id);
        return ResultUtils.success();
    }

    @GetMapping("/tenant/list")
    @Operation(summary = "我发起的预约", description = "租客视角的预约列表")
    public Result<PageVO<AppointmentVO>> findAsTenant(@RequestParam(required = false) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(appointmentService.findAsTenant(status, pageNo, pageSize));
    }

    @GetMapping("/landlord/list")
    @Operation(summary = "我收到的预约", description = "房东视角的预约列表")
    public Result<PageVO<AppointmentVO>> findAsLandlord(@RequestParam(required = false) Integer status,
        @RequestParam(required = false) Long startTime, @RequestParam(required = false) Long endTime,
        @RequestParam(required = false) Long appointmentId,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(appointmentService.findAsLandlord(status, pageNo, pageSize, startTime, endTime, appointmentId));
    }
}
