package com.boxim.legal.core.service;

import com.boxim.legal.chat.domain.vo.MessageVO;
import java.util.List;

public interface ChatEvidenceProvider {
    /** Upper bound for any chat window; the configured legal.memory.chat-window-limit applies below it. */
    int MAX_WINDOW = 500;

    List<MessageVO> recentMessages(Long tenantId, Long conversationId, int limit);

    /** Bypass cached windows for the final consistency check. */
    default List<MessageVO> freshMessages(Long tenantId, Long conversationId, int limit) {
        return recentMessages(tenantId, conversationId, limit);
    }
}
