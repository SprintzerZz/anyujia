package com.bx.implatform.controller;

import com.bx.implatform.dto.MessageTailCheckDTO;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.SessionContext;
import com.bx.implatform.util.RateLimiter;
import com.bx.implatform.vo.MessageTailVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;

@Tag(name = "消息同步校验")
@RestController
@RequestMapping("/message/sync")
@RequiredArgsConstructor
public class MessageSyncController {

    private final PrivateMessageService privateMessageService;
    private final GroupMessageService groupMessageService;
    private final RateLimiter rateLimiter;

    @PostMapping("/tail")
    @Operation(summary = "批量尾部消息序号校验", description = "返回指定私聊和群聊会话的服务端最新可见序号，用于检测尾部静默丢消息")
    public Result<MessageTailVO> checkTail(@Valid @RequestBody MessageTailCheckDTO dto) {
        com.bx.implatform.bench.BenchRuntimeConfig.recordTailCheck();
        Long userId = SessionContext.getSession().getUserId();
        rateLimiter.checkMessageTail(userId);
        MessageTailVO vo = new MessageTailVO();
        vo.setPrivateMaxSeqNos(dto.getFriendIds() == null || dto.getFriendIds().isEmpty()
                ? Collections.emptyMap()
                : privateMessageService.findMaxSeqNos(dto.getFriendIds()));
        vo.setGroupMaxSeqNos(dto.getGroupIds() == null || dto.getGroupIds().isEmpty()
                ? Collections.emptyMap()
                : groupMessageService.findMaxSeqNos(dto.getGroupIds()));
        return ResultUtils.success(vo);
    }
}
