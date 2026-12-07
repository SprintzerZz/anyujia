package com.bx.implatform.controller;

import com.bx.implatform.dto.PushDeviceDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.PushDeviceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "离线推送")
@RestController
@RequestMapping("/push/device")
@RequiredArgsConstructor
public class PushDeviceController {

    private final PushDeviceService pushDeviceService;

    @PostMapping("/bind")
    @Operation(summary = "绑定推送设备", description = "App 启动并登录后上报 uni-push 的 cid")
    public Result bind(@Valid @RequestBody PushDeviceDTO dto) {
        pushDeviceService.bind(dto);
        return ResultUtils.success();
    }

    @PostMapping("/unbind")
    @Operation(summary = "解绑推送设备", description = "退出登录前调用，避免退出后仍收到推送")
    public Result unbind(@Valid @RequestBody PushDeviceDTO dto) {
        pushDeviceService.unbind(dto.getCid().trim());
        return ResultUtils.success();
    }
}
