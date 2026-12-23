package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/**
 * 批量尾部消息序号校验响应
 */
@Data
@Schema(description = "批量尾部消息序号校验结果VO")
public class MessageTailVO {

    @Schema(description = "私聊会话服务端最新序号映射 friendId -> maxSeqNo")
    private Map<Long, Long> privateMaxSeqNos;

    @Schema(description = "群聊会话服务端最新序号映射 groupId -> maxSeqNo")
    private Map<Long, Long> groupMaxSeqNos;
}
