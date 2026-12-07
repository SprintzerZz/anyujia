package com.bx.implatform.controller;

import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.HouseFavoriteService;
import com.bx.implatform.vo.HouseVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "房源收藏与足迹")
@RestController
@RequestMapping("/house")
@RequiredArgsConstructor
public class HouseFavoriteController {

    private final HouseFavoriteService houseFavoriteService;

    @PostMapping("/favorite/{houseId}")
    @Operation(summary = "收藏房源", description = "收藏房源,重复收藏不报错")
    public Result favorite(@NotNull @PathVariable Long houseId) {
        houseFavoriteService.favorite(houseId);
        return ResultUtils.success();
    }

    @DeleteMapping("/favorite/{houseId}")
    @Operation(summary = "取消收藏", description = "取消收藏房源")
    public Result unfavorite(@NotNull @PathVariable Long houseId) {
        houseFavoriteService.unfavorite(houseId);
        return ResultUtils.success();
    }

    @GetMapping("/favorite/list")
    @Operation(summary = "我的收藏", description = "分页查询我收藏的房源")
    public Result<PageVO<HouseVO>> findFavorites(@Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseFavoriteService.findFavorites(pageNo, pageSize));
    }

    @GetMapping("/history/list")
    @Operation(summary = "浏览足迹", description = "分页查询我浏览过的房源")
    public Result<PageVO<HouseVO>> findHistory(@Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "10") Long pageSize) {
        return ResultUtils.success(houseFavoriteService.findHistory(pageNo, pageSize));
    }

    @DeleteMapping("/history/clear")
    @Operation(summary = "清空浏览足迹", description = "清空我的浏览足迹")
    public Result clearHistory() {
        houseFavoriteService.clearHistory();
        return ResultUtils.success();
    }
}
