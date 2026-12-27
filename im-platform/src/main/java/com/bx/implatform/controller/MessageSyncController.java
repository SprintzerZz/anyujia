package com.bx.implatform.controller;

import com.bx.implatform.dto.ClientReorderMetricsDTO;
import com.bx.implatform.dto.MessageTailCheckDTO;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;

@Tag(name = "消息同步校验")
@RestController
@RequestMapping("/message/sync")
public class MessageSyncController {

    private final PrivateMessageService privateMessageService;
    private final GroupMessageService groupMessageService;
    private final RateLimiter rateLimiter;
    private final MessageObservabilityMetrics observabilityMetrics;

    public MessageSyncController(PrivateMessageService privateMessageService,
                                 GroupMessageService groupMessageService,
                                 RateLimiter rateLimiter) {
        this(privateMessageService, groupMessageService, rateLimiter, (MessageObservabilityMetrics) null);
    }

    @Autowired
    public MessageSyncController(PrivateMessageService privateMessageService,
                                 GroupMessageService groupMessageService,
                                 RateLimiter rateLimiter,
                                 ObjectProvider<MessageObservabilityMetrics> metricsProvider) {
        this(privateMessageService, groupMessageService, rateLimiter,
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public MessageSyncController(PrivateMessageService privateMessageService,
                                 GroupMessageService groupMessageService,
                                 RateLimiter rateLimiter,
                                 MessageObservabilityMetrics observabilityMetrics) {
        this.privateMessageService = privateMessageService;
        this.groupMessageService = groupMessageService;
        this.rateLimiter = rateLimiter;
        this.observabilityMetrics = observabilityMetrics;
    }

    @PostMapping("/tail")
    @Operation(summary = "批量尾部消息序号校验", description = "返回指定私聊和群聊会话的服务端最新可见序号，用于检测尾部静默丢消息")
    public Result<MessageTailVO> checkTail(@Valid @RequestBody MessageTailCheckDTO dto) {
        com.bx.implatform.bench.BenchRuntimeConfig.recordTailCheck();
        Long userId = SessionContext.getSession().getUserId();
        try {
            rateLimiter.checkMessageTail(userId);
        } catch (GlobalException e) {
            if (observabilityMetrics != null) {
                observabilityMetrics.recordTailCheck("rate_limited");
            }
            throw e;
        }
        MessageTailVO vo = new MessageTailVO();
        vo.setPrivateMaxSeqNos(dto.getFriendIds() == null || dto.getFriendIds().isEmpty()
                ? Collections.emptyMap()
                : privateMessageService.findMaxSeqNos(dto.getFriendIds()));
        vo.setGroupMaxSeqNos(dto.getGroupIds() == null || dto.getGroupIds().isEmpty()
                ? Collections.emptyMap()
                : groupMessageService.findMaxSeqNos(dto.getGroupIds()));
        if (observabilityMetrics != null) {
            observabilityMetrics.recordTailCheck("accepted");
        }
        return ResultUtils.success(vo);
    }

    @PostMapping("/metrics")
    @Operation(summary = "上报客户端消息保序与补拉遥测指标", description = "汇总客户端乱序率、重排等待耗时、补拉风暴及缓冲区溢出指标写入 Prometheus")
    public Result<Void> reportMetrics(@Valid @RequestBody ClientReorderMetricsDTO dto) {
        Long userId = SessionContext.getSession().getUserId();
        rateLimiter.checkMessageTail(userId);
        if (observabilityMetrics != null) {
            observabilityMetrics.recordClientMetrics(dto);
        }
        return ResultUtils.success();
    }
}
