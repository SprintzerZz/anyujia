package com.bx.implatform.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * 缺口补拉与同步基线响应：区分可见消息、服务端确认可跳过的合法缺口以及暂存未确认状态
 */
@Data
@Schema(description = "消息补拉与缺口确认结果VO")
public class MessageSyncVO<T> {

    @Schema(description = "本次拉取区间内对当前用户可见的消息（按 seqNo 升序）")
    private List<T> messages;

    @Schema(description = "服务端确认永久不可见、客户端允许跳过的序号区间（仅在一致性确认后返回）")
    private List<SeqRangeVO> skipRanges;

    @Schema(description = "当前用户在会话中的有效同步起点序号（请求包含基线时返回；无可可见消息时为 serverMaxSeqNo + 1）")
    private Long syncStartSeqNo;

    @Schema(description = "服务端该会话当前已分配的最大序号")
    private Long serverMaxSeqNo;

    @Schema(description = "本次请求的区间是否因单次上限截断而仍有后续序号")
    private Boolean hasMore;

    @Schema(description = "下次分页建议起始序号（hasMore 为 true 时为本次结束序号+1，否则为本次结束序号）")
    private Long nextSeqNo;

    @Schema(description = "待写暂存区一致性是否已确认（false 表示刷盘未确认，客户端不得跳过缺口）")
    private Boolean confirmed;
}
