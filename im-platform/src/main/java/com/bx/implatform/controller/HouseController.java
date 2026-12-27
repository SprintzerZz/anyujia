package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.dto.HouseDTO;
import com.bx.implatform.dto.HouseMapQueryDTO;
import com.bx.implatform.dto.HouseQueryDTO;
import com.bx.implatform.dto.ReviewDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.HouseService;
import com.bx.implatform.vo.HouseContactVO;
import com.bx.implatform.vo.HouseMapVO;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "房源")
@RestController
@RequestMapping("/house")
@RequiredArgsConstructor
public class HouseController {

    private final HouseService houseService;

    @RepeatSubmit
    @PostMapping("/publish")
    @Operation(summary = "发布房源", description = "认证房东发布房源,发布后等待审核")
    public Result<Long> publish(@Valid @RequestBody HouseDTO dto) {
        return ResultUtils.success(houseService.publish(dto));
    }

    @RepeatSubmit
    @PutMapping("/modify")
    @Operation(summary = "编辑房源", description = "编辑后重新进入待审核状态")
    public Result modify(@Valid @RequestBody HouseDTO dto) {
        houseService.modify(dto);
        return ResultUtils.success();
    }

    @PutMapping("/offline/{id}")
    @Operation(summary = "下架房源", description = "下架已上架的房源")
    public Result offline(@NotNull @PathVariable Long id) {
        houseService.offline(id);
        return ResultUtils.success();
    }

    @PutMapping("/online/{id}")
    @Operation(summary = "重新上架房源", description = "重新上架已下架的房源")
    public Result online(@NotNull @PathVariable Long id) {
        houseService.online(id);
        return ResultUtils.success();
    }

    @DeleteMapping("/delete/{id}")
    @Operation(summary = "删除房源", description = "删除自己发布的房源")
    public Result delete(@NotNull @PathVariable Long id) {
        houseService.delete(id);
        return ResultUtils.success();
    }

    @GetMapping("/mine")
    @Operation(summary = "我发布的房源", description = "分页查询我发布的房源")
    public Result<PageVO<HouseVO>> findMine(@RequestParam(required = false) @Min(0) @Max(3) Integer status,
        @Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseService.findMine(pageNo, pageSize, status));
    }

    @PostMapping("/search")
    @Operation(summary = "找房", description = "按条件分页查询已上架房源")
    public Result<PageVO<HouseVO>> search(@Valid @RequestBody HouseQueryDTO dto) {
        return ResultUtils.success(houseService.search(dto));
    }

    @PostMapping("/map")
    @Operation(summary = "地图找房", description = "查询地图可视区域内的已上架房源")
    public Result<List<HouseMapVO>> findForMap(@Valid @RequestBody HouseMapQueryDTO dto) {
        return ResultUtils.success(houseService.findForMap(dto));
    }

    @GetMapping("/chat/{id}")
    @Operation(summary = "私聊房源摘要，不记录浏览足迹")
    public Result<HouseVO> chatSummary(@NotNull @PathVariable Long id) {
        return ResultUtils.success(houseService.chatSummary(id));
    }

    @GetMapping("/find/{id}")
    @Operation(summary = "房源详情", description = "查询房源详情及图片")
    public Result<HouseVO> findById(@NotNull @PathVariable Long id) {
        return ResultUtils.success(houseService.findById(id));
    }

    @RepeatSubmit(interval = 2000)
    @PostMapping("/contact/{id}")
    @Operation(summary = "联系房东", description = "自动添加房东为好友并发送房源卡片")
    public Result<HouseContactVO> contact(@NotNull @PathVariable Long id) {
        return ResultUtils.success(houseService.contact(id));
    }

    @GetMapping("/admin/pending")
    @Operation(summary = "待审核房源(管理员)", description = "分页查询待审核房源")
    public Result<PageVO<HouseVO>> findPending(@Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseService.findPending(pageNo, pageSize));
    }

    @RepeatSubmit
    @PostMapping("/admin/review")
    @Operation(summary = "审核房源(管理员)", description = "通过后房源上架")
    public Result review(@Valid @RequestBody ReviewDTO dto) {
        houseService.review(dto);
        return ResultUtils.success();
    }
}
