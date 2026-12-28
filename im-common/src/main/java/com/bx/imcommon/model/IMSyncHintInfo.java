package com.bx.imcommon.model;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * P3-08 / P3-10 / P4-11 慢连接降级后恢复可写时，服务端下发的会话尾序号核对提示（cmd = 8）。
 * 客户端收到后触发对应群聊与私聊会话的 verifyTails / 缺口补拉，确保最后一条消息不遗漏。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class IMSyncHintInfo {

    /** groupId -> 被降级期间观测到的最高群内 seqNo */
    private Map<Long, Long> groupTails;

    /** P4-11 peerUserId -> 被降级期间观测到的最高私聊会话 seqNo（向后兼容增量字段） */
    private Map<Long, Long> privateTails;

    public IMSyncHintInfo(Map<Long, Long> groupTails) {
        this.groupTails = groupTails;
    }
}
