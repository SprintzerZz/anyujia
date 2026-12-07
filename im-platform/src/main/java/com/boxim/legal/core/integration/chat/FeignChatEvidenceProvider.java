package com.boxim.legal.core.integration.chat;

import com.boxim.legal.chat.domain.dto.MessageListReqDTO;
import com.boxim.legal.chat.domain.vo.MessageVO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.service.ChatEvidenceProvider;
import com.boxim.legal.core.service.LegalShortTermMemoryService;
import com.boxim.legal.support.domain.ApiResult;
import com.boxim.legal.support.domain.ResultCode;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class FeignChatEvidenceProvider implements ChatEvidenceProvider {
    private final LegalChatGateway chatFeignClient;
    private final com.boxim.legal.core.service.LegalResilientCallExecutor resilientCallExecutor;
    private final LegalShortTermMemoryService memoryService;

    @Autowired
    public FeignChatEvidenceProvider(LegalChatGateway chatFeignClient,
                                     com.boxim.legal.core.service.LegalResilientCallExecutor resilientCallExecutor,
                                     LegalShortTermMemoryService memoryService) {
        this.chatFeignClient = chatFeignClient;
        this.resilientCallExecutor = resilientCallExecutor;
        this.memoryService = memoryService;
    }

    public FeignChatEvidenceProvider(LegalChatGateway chatFeignClient, LegalShortTermMemoryService memoryService) {
        this(chatFeignClient, new com.boxim.legal.core.service.LegalResilientCallExecutor(), memoryService);
    }

    @Override
    public List<MessageVO> recentMessages(Long tenantId, Long conversationId, int limit) {
        int boundedLimit = memoryService.normalizeLimit(limit);
        var cached = memoryService.getChatWindow(tenantId, conversationId, boundedLimit);
        if (cached.isPresent()) {
            return cached.get();
        }
        return freshMessages(tenantId, conversationId, boundedLimit);
    }

    @Override
    public List<MessageVO> freshMessages(Long tenantId, Long conversationId, int limit) {
        int boundedLimit = memoryService.normalizeLimit(limit);
        try {
            MessageListReqDTO request = new MessageListReqDTO();
            request.setSessionId(conversationId);
            request.setCount(boundedLimit);
            ApiResult<List<MessageVO>> response = resilientCallExecutor.execute("chat",
                    () -> chatFeignClient.messages(tenantId, "app", request), () -> null);
            if (response == null || response.getCode() != ResultCode.SUCCESS.getCode() || response.getData() == null) {
                throw new IllegalStateException("Chat evidence response unavailable");
            }
            List<MessageVO> messages = response.getData();
            memoryService.putChatWindow(tenantId, conversationId, boundedLimit, messages);
            return messages;
        } catch (Exception ex) {
            log.warn("Chat evidence unavailable for conversation {}: {}", conversationId, ex.getMessage());
            throw new IllegalStateException("Chat evidence unavailable for consistency check", ex);
        }
    }
}
