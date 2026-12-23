package com.bx.implatform.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Data
@Schema(description = "批量尾部消息序号校验DTO")
public class MessageTailCheckDTO {

    @Size(max = 100, message = "单次最多校验100个私聊会话")
    @Schema(description = "需要校验尾部序号的好友id列表")
    private List<Long> friendIds;

    @Size(max = 100, message = "单次最多校验100个群聊会话")
    @Schema(description = "需要校验尾部序号的群聊id列表")
    private List<Long> groupIds;
}
