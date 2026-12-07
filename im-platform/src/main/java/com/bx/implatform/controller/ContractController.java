package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.ContractCreateDTO;
import com.bx.implatform.dto.ContractRejectDTO;
import com.bx.implatform.dto.ContractSignDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.ContractService;
import com.bx.implatform.vo.ContractCandidateVO;
import com.bx.implatform.vo.ContractVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;

@Tag(name = "电子合同")
@RestController
@RequestMapping("/contract")
@RequiredArgsConstructor
public class ContractController {

    private final ContractService contractService;

    @GetMapping("/candidates/{houseId}")
    @Operation(summary = "可签约租客", description = "咨询或预约过该房源的租客")
    public Result<List<ContractCandidateVO>> findCandidates(@NotNull @PathVariable Long houseId) {
        return ResultUtils.success(contractService.findCandidates(houseId));
    }

    @RepeatSubmit
    @PostMapping("/create")
    @Operation(summary = "发起合同", description = "房东填写合同条款并签名")
    public Result<ContractVO> create(@Valid @RequestBody ContractCreateDTO dto) {
        return ResultUtils.success(contractService.create(dto));
    }

    @RepeatSubmit(interval = 3000)
    @PostMapping("/sign")
    @Operation(summary = "签署合同", description = "租客填写身份信息并签名,生成合同PDF")
    public Result<ContractVO> sign(@Valid @RequestBody ContractSignDTO dto) {
        return ResultUtils.success(contractService.sign(dto));
    }

    @RepeatSubmit(interval = 2000)
    @PutMapping("/reject")
    @Operation(summary = "拒签合同", description = "租客拒签")
    public Result reject(@Valid @RequestBody ContractRejectDTO dto) {
        contractService.reject(dto);
        return ResultUtils.success();
    }

    @RepeatSubmit(interval = 2000)
    @PutMapping("/cancel/{id}")
    @Operation(summary = "撤销合同", description = "房东撤销待签署的合同")
    public Result cancel(@NotNull @PathVariable Long id) {
        contractService.cancel(id);
        return ResultUtils.success();
    }

    @GetMapping("/find/{id}")
    @Operation(summary = "合同详情", description = "合同双方和管理员可见")
    public Result<ContractVO> findById(@NotNull @PathVariable Long id) {
        return ResultUtils.success(contractService.findById(id));
    }

    @GetMapping("/pdf/{id}")
    @Operation(summary = "下载合同PDF", description = "合同双方和管理员可下载")
    public ResponseEntity<byte[]> downloadPdf(@NotNull @PathVariable Long id) {
        byte[] data = contractService.loadPdf(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(ContentDisposition.inline()
            .filename("租赁合同-" + id + ".pdf", StandardCharsets.UTF_8).build());
        return ResponseEntity.ok().headers(headers).body(data);
    }

    @GetMapping("/tenant/list")
    @Operation(summary = "我签署的合同", description = "租客视角的合同列表")
    public Result<PageVO<ContractVO>> findAsTenant(@RequestParam(required = false) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(contractService.findAsTenant(status, pageNo, pageSize));
    }

    @GetMapping("/landlord/list")
    @Operation(summary = "我发起的合同", description = "房东视角的合同列表")
    public Result<PageVO<ContractVO>> findAsLandlord(@RequestParam(required = false) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(contractService.findAsLandlord(status, pageNo, pageSize));
    }
}
