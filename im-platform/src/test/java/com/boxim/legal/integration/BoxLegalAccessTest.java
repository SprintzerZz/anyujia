package com.boxim.legal.integration;

import com.boxim.legal.chat.domain.dto.AgentMessageReqDTO;
import com.boxim.legal.chat.domain.dto.MessageListReqDTO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.mapper.LegalAgentConversationMapper;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoxLegalAccessTest {
    private final ContractMapper contracts = mock(ContractMapper.class);
    private final PrivateMessageMapper messages = mock(PrivateMessageMapper.class);
    private final PrivateMessageBatchStore batch = mock(PrivateMessageBatchStore.class);
    private final LegalAgentConversationMapper bindings = mock(LegalAgentConversationMapper.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final com.boxim.legal.core.mapper.LegalChatSessionMapper sessions =
            mock(com.boxim.legal.core.mapper.LegalChatSessionMapper.class);
    private final LegalChatGateway gateway = new LegalChatGateway(contracts, messages, batch, bindings, jdbc, sessions);

    @Test
    void landlordCannotReadTenantEvidenceEvenWhenContractExists() {
        Contract contract = new Contract();
        contract.setId(100L); contract.setTenantId(10L); contract.setLandlordId(20L);
        when(contracts.selectById(100L)).thenReturn(contract);
        MessageListReqDTO request = new MessageListReqDTO(); request.setSessionId(100L); request.setCount(100);
        assertThatThrownBy(() -> gateway.messages(20L, "sys", request)).isInstanceOf(GlobalException.class);
        verifyNoInteractions(messages, batch, jdbc);
    }

    @Test
    void missingContractCannotBeUsedAsConversation() {
        assertThatThrownBy(() -> gateway.requireContract(10L, 999L)).isInstanceOf(GlobalException.class);
        verifyNoInteractions(messages, batch);
    }

    @Test
    void tenantCanUseOwnContract() {
        Contract contract = new Contract(); contract.setTenantId(10L);
        when(contracts.selectById(100L)).thenReturn(contract);
        assertThat(gateway.requireContract(10L, 100L)).isSameAs(contract);
    }

    @Test
    void chatSessionScopeComesFromTheTenantsOwnSession() {
        var session = new com.boxim.legal.core.domain.entity.LegalChatSession();
        session.setId(900L); session.setTenantId(10L); session.setLandlordId(20L); session.setHouseId(30L);
        when(sessions.selectOne(any())).thenReturn(session);
        assertThat(gateway.requireScope(10L, 900L)).isEqualTo(new LegalChatGateway.ChatScope(900L, 10L, 20L, 30L));
        verifyNoInteractions(contracts);
    }

    @Test
    void unknownSessionFallsBackToRentContractOwnership() {
        Contract contract = new Contract();
        contract.setId(100L); contract.setTenantId(10L); contract.setLandlordId(20L);
        when(contracts.selectById(100L)).thenReturn(contract);
        assertThat(gateway.requireScope(10L, 100L).landlordId()).isEqualTo(20L);
        assertThatThrownBy(() -> gateway.requireScope(20L, 100L)).isInstanceOf(GlobalException.class);
    }

    @Test
    void replyCannotBeDeliveredToAnotherTenantsBinding() {
        AgentMessageReqDTO request = new AgentMessageReqDTO();
        request.setChatConversationId(999L); request.setContent("private answer");
        assertThatThrownBy(() -> gateway.sendAgentMessage(10L, "service", request)).isInstanceOf(GlobalException.class);
        verifyNoInteractions(jdbc, messages);
    }
}
