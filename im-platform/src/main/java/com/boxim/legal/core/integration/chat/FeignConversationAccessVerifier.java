package com.boxim.legal.core.integration.chat;

import com.boxim.legal.chat.domain.dto.MessageListReqDTO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.service.ConversationAccessVerifier;
import com.boxim.legal.support.domain.ApiResult;
import com.boxim.legal.support.domain.ResultCode;
import com.boxim.legal.support.exception.ServiceException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class FeignConversationAccessVerifier implements ConversationAccessVerifier {
    private final LegalChatGateway chatFeignClient;

    @Override
    public void requireTenantAccess(Long tenantId, Long conversationId) {
        MessageListReqDTO request = new MessageListReqDTO();
        request.setSessionId(conversationId);
        request.setCount(1);
        ApiResult<?> response = chatFeignClient.messages(tenantId, "app", request);
        if (response == null || response.getCode() != ResultCode.SUCCESS.getCode()) {
            throw new ServiceException("无权访问该租赁会话", ResultCode.TOKEN_CHECK_FAILED.getCode());
        }
    }
}
