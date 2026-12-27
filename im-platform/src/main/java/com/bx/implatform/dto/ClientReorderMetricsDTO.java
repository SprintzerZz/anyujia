package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 客户端消息重排与补拉观测指标上报 DTO（批量聚合上报，控制载荷与基数避免放大服务端压力）
 */
@Data
@Schema(description = "客户端重排与补拉指标上报")
public class ClientReorderMetricsDTO {

    @Schema(description = "客户端平台: web | uniapp | app | h5 | mp")
    private String platform = "web";

    @Schema(description = "会话类型: private | group")
    private String chatType = "group";

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内实时收到的消息总数")
    private int receivedCount;

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内乱序到达的消息数")
    private int outOfOrderCount;

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内客户端实际发起的补拉请求次数")
    private int gapPullTriggered;

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内因乱序消息及时到达而自动取消的补拉次数")
    private int gapPullCancelled;

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内触发的补拉风暴/连续重试/并发排队事件次数")
    private int stormEvents;

    @Min(0)
    @Max(100000)
    @Schema(description = "窗口内乱序缓冲区触发容量上限淘汰的次数")
    private int bufferOverflows;

    @Size(max = 200)
    @Schema(description = "窗口内乱序重排等待耗时样本列表(ms)，单批最多200个样本")
    private List<Long> reorderWaitMsSamples;
}
