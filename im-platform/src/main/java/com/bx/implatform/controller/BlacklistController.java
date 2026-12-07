package com.bx.implatform.controller;

import com.bx.implatform.annotation.RepeatSubmit;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.BlacklistService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.vo.BlacklistVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@Tag(name = "黑名单")
@RestController
@RequestMapping("/blacklist")
@RequiredArgsConstructor
public class BlacklistController {

    private final BlacklistService blacklistService;

    @RepeatSubmit
    @PostMapping("/add/{userId}")
    @Operation(summary = "拉黑用户", description = "拉黑后双方都无法私聊、加好友、联系房源、预约看房、发起合同和通话")
    public Result add(@NotNull @PathVariable Long userId) {
        blacklistService.add(userId);
        return ResultUtils.success();
    }

    @DeleteMapping("/remove/{userId}")
    @Operation(summary = "移出黑名单", description = "移出黑名单")
    public Result remove(@NotNull @PathVariable Long userId) {
        blacklistService.remove(userId);
        return ResultUtils.success();
    }

    @GetMapping("/list")
    @Operation(summary = "我的黑名单", description = "查询我拉黑的用户")
    public Result<List<BlacklistVO>> list() {
        return ResultUtils.success(blacklistService.findBlacklist());
    }

    @GetMapping("/check/{userId}")
    @Operation(summary = "是否已拉黑", description = "查询我是否拉黑了该用户")
    public Result<Boolean> check(@NotNull @PathVariable Long userId) {
        return ResultUtils.success(blacklistService.isBlacked(SessionContext.getSession().getUserId(), userId));
    }
}
