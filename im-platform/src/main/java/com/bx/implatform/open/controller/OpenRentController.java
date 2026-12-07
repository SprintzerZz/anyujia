package com.bx.implatform.open.controller;

import com.bx.implatform.open.interceptor.OpenOAuthInterceptor;
import com.bx.implatform.open.interceptor.RequireOpenScopes;
import com.bx.implatform.open.service.OpenAuthContext;
import com.bx.implatform.open.service.OpenRentEvidenceService;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Tag(name = "开放平台租房只读接口")
@RestController
@RequestMapping("/open/v1/rent")
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
@RequiredArgsConstructor
public class OpenRentController {

    private final OpenRentEvidenceService evidenceService;

    private OpenAuthContext auth(HttpServletRequest request) {
        return (OpenAuthContext) request.getAttribute(OpenOAuthInterceptor.ATTR_OPEN_AUTH);
    }

    @GetMapping("/profile")
    @RequireOpenScopes({"rent:profile.read"})
    @Operation(summary = "获取当前授权租客基础信息")
    public Result<Map<String, Object>> profile(HttpServletRequest request) {
        return ResultUtils.success(evidenceService.getUserProfile(auth(request).userId()));
    }

    @GetMapping("/contracts")
    @RequireOpenScopes({"rent:contract.read"})
    @Operation(summary = "获取当前授权租客的租赁合同列表（已脱敏）")
    public Result<List<Map<String, Object>>> contracts(HttpServletRequest request) {
        return ResultUtils.success(evidenceService.listTenantContracts(auth(request).userId()));
    }

    @GetMapping("/contracts/{contractId}/evidence-bundle")
    @RequireOpenScopes({
        "rent:contract.read",
        "rent:house.read",
        "rent:chat.read",
        "rent:landlord_credit.read"
    })
    @Operation(summary = "一键拉取四维法律分析证据包（房东脱敏信用 + 房源 + 合同 + 私聊）")
    public Result<Map<String, Object>> evidenceBundle(
        @PathVariable Long contractId,
        @RequestParam(defaultValue = "200") int chatLimit,
        HttpServletRequest request
    ) {
        return ResultUtils.success(
            evidenceService.getContractEvidenceBundle(auth(request).userId(), contractId, chatLimit)
        );
    }

    @GetMapping("/landlords/{landlordId}/credit")
    @RequireOpenScopes({"rent:landlord_credit.read"})
    @Operation(summary = "获取脱敏房东信用画像")
    public Result<Map<String, Object>> landlordCredit(@PathVariable Long landlordId) {
        return ResultUtils.success(evidenceService.getLandlordCredit(landlordId));
    }

    @GetMapping("/appointments")
    @RequireOpenScopes({"rent:appointment.read"})
    @Operation(summary = "获取当前授权租客的看房预约列表")
    public Result<List<Map<String, Object>>> appointments(HttpServletRequest request) {
        return ResultUtils.success(evidenceService.listTenantAppointments(auth(request).userId()));
    }
}
