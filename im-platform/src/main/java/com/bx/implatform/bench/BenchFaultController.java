package com.bx.implatform.bench;

import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.service.impl.GroupMessageBatchStore;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 仅在独立压测环境（im.bench.fault.enabled=true）注册的故障注入与埋点控制端点。
 */
@RestController
@RequestMapping("/bench/fault")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "im.bench.fault", name = "enabled", havingValue = "true", matchIfMissing = false)
public class BenchFaultController {

    private final GroupMessageBatchStore groupBatchStore;
    private final PrivateMessageBatchStore privateBatchStore;

    @PostMapping("/config")
    public Result<Map<String, Object>> updateConfig(@RequestBody Map<String, Object> body) {
        if (body.containsKey("sendDelayRatio")) {
            BenchRuntimeConfig.sendDelayRatio = ((Number) body.get("sendDelayRatio")).doubleValue();
        }
        if (body.containsKey("sendDelayMaxMs")) {
            BenchRuntimeConfig.sendDelayMaxMs = ((Number) body.get("sendDelayMaxMs")).intValue();
        }
        if (body.containsKey("holdBeforeDeliveryCleanupMs")) {
            BenchRuntimeConfig.holdBeforeDeliveryCleanupMs = ((Number) body.get("holdBeforeDeliveryCleanupMs")).intValue();
        }
        if (body.containsKey("holdBatchFlush")) {
            BenchRuntimeConfig.holdBatchFlush = Boolean.TRUE.equals(body.get("holdBatchFlush"));
        }
        if (body.containsKey("holdFlushBeforeInsertMs")) {
            BenchRuntimeConfig.holdFlushBeforeInsertMs = ((Number) body.get("holdFlushBeforeInsertMs")).intValue();
        }
        if (body.containsKey("holdFlushBeforeAckMs")) {
            BenchRuntimeConfig.holdFlushBeforeAckMs = ((Number) body.get("holdFlushBeforeAckMs")).intValue();
        }
        if (body.containsKey("failSyncFlush")) {
            BenchRuntimeConfig.failSyncFlush = Boolean.TRUE.equals(body.get("failSyncFlush"));
        }
        if (body.containsKey("failSyncRedis")) {
            BenchRuntimeConfig.failSyncRedis = Boolean.TRUE.equals(body.get("failSyncRedis"));
        }
        if (body.containsKey("syncInjectErrorCode")) {
            BenchRuntimeConfig.syncInjectErrorCode = ((Number) body.get("syncInjectErrorCode")).intValue();
        }
        if (body.containsKey("syncInjectDelayMs")) {
            BenchRuntimeConfig.syncInjectDelayMs = ((Number) body.get("syncInjectDelayMs")).intValue();
        }
        if (body.containsKey("syncInjectRemaining")) {
            BenchRuntimeConfig.syncInjectRemaining.set(((Number) body.get("syncInjectRemaining")).intValue());
        }
        if (body.containsKey("groupLegacyLock")) {
            BenchRuntimeConfig.GROUP_LEGACY_LOCK = Boolean.TRUE.equals(body.get("groupLegacyLock"));
        }
        return ResultUtils.success(BenchRuntimeConfig.snapshotMetrics(false));
    }

    @PostMapping("/reset")
    public Result<Map<String, Object>> reset() {
        BenchRuntimeConfig.resetFaults();
        BenchRuntimeConfig.resetMetrics();
        return ResultUtils.success(BenchRuntimeConfig.snapshotMetrics(false));
    }

    @PostMapping("/resetMetrics")
    public Result<Map<String, Object>> resetMetrics() {
        BenchRuntimeConfig.resetMetrics();
        return ResultUtils.success(BenchRuntimeConfig.snapshotMetrics(false));
    }

    @PostMapping("/flushNow")
    public Result<String> flushNow() {
        groupBatchStore.flushPending();
        privateBatchStore.flushPending();
        return ResultUtils.success("flushed");
    }

    @PostMapping("/replayPrivateDlq/{id}")
    public Result<Boolean> replayPrivateDlq(@org.springframework.web.bind.annotation.PathVariable Long id,
                                            @RequestParam(required = false) String repairedLocalId) {
        boolean ok = privateBatchStore.replayDlqMessage(id, msg -> {
            if (repairedLocalId != null && !repairedLocalId.isBlank()) {
                msg.setLocalId(repairedLocalId);
            } else if (msg.getLocalId() != null && msg.getLocalId().length() > 32) {
                msg.setLocalId(msg.getLocalId().substring(0, 32));
            }
            return msg;
        });
        return ResultUtils.success(ok);
    }

    @GetMapping("/metrics")
    public Result<Map<String, Object>> metrics(@RequestParam(defaultValue = "false") boolean buckets) {
        return ResultUtils.success(BenchRuntimeConfig.snapshotMetrics(buckets));
    }
}
