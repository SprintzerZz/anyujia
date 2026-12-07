package com.boxim.legal.core.service;

public interface ConversationAccessVerifier {
    void requireTenantAccess(Long tenantId, Long conversationId);
}
