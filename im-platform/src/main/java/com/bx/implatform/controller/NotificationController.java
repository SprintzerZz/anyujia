package com.bx.implatform.controller;

import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.NotificationService;
import com.bx.implatform.vo.NotificationVO;
import com.bx.implatform.vo.PageVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "站内通知")
@RestController
@RequestMapping("/notification")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    @GetMapping("/list")
    @Operation(summary = "通知列表", description = "分页查询我的通知")
    public Result<PageVO<NotificationVO>> findMine(@Min(1) @RequestParam(defaultValue = "1") Long pageNo,
        @Min(1) @Max(50) @RequestParam(defaultValue = "20") Long pageSize) {
        return ResultUtils.success(notificationService.findMine(pageNo, pageSize));
    }

    @GetMapping("/unread/count")
    @Operation(summary = "未读通知数", description = "查询未读通知数量")
    public Result<Long> countUnread() {
        return ResultUtils.success(notificationService.countUnread());
    }

    @PutMapping("/read/{id}")
    @Operation(summary = "标记已读", description = "将一条通知标记为已读")
    public Result markRead(@NotNull @PathVariable Long id) {
        notificationService.markRead(id);
        return ResultUtils.success();
    }

    @PutMapping("/read/all")
    @Operation(summary = "全部已读", description = "将所有通知标记为已读")
    public Result markAllRead() {
        notificationService.markRead(null);
        return ResultUtils.success();
    }
}
