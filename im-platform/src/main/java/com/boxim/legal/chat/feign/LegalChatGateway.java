package com.boxim.legal.chat.feign;

import com.boxim.legal.chat.domain.dto.*;
import com.boxim.legal.chat.domain.vo.*;
import com.boxim.legal.core.domain.entity.LegalChatSession;
import com.boxim.legal.core.mapper.LegalChatSessionMapper;
import com.boxim.legal.core.service.ChatEvidenceProvider;
import com.boxim.legal.support.domain.ApiResult;
import com.boxim.legal.core.mapper.LegalAgentConversationMapper;
import com.boxim.legal.core.domain.entity.LegalAgentConversation;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import com.bx.implatform.util.ConvUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * conversationId is either a legal_chat_session ID (assistant opened from a private chat) or a rent_contract ID;
 * agent conversationId is a private legal_contract ID.
 */
@Component
@RequiredArgsConstructor
public class LegalChatGateway {
    private static final int TEXT = 0;
    private static final int FILE = 2;
    private static final int RECALLED = 2;

    private final ContractMapper contracts;
    private final PrivateMessageMapper messages;
    private final PrivateMessageBatchStore batchStore;
    private final LegalAgentConversationMapper bindings;
    private final JdbcTemplate jdbc;
    private final LegalChatSessionMapper sessions;

    /** The tenant/landlord pair and house a legal conversation ID stands for. */
    public record ChatScope(Long id, Long tenantId, Long landlordId, Long houseId) { }

    public Contract requireContract(Long tenantId, Long contractId) {
        Contract contract = contracts.selectById(contractId);
        if (contract == null || !Objects.equals(tenantId, contract.getTenantId())) {
            throw new GlobalException("合同不存在或无权访问");
        }
        return contract;
    }

    public ChatScope requireScope(Long tenantId, Long conversationId) {
        LegalChatSession session = conversationId == null || tenantId == null ? null
                : sessions.selectOne(new LambdaQueryWrapper<LegalChatSession>()
                .eq(LegalChatSession::getId, conversationId).eq(LegalChatSession::getTenantId, tenantId));
        if (session != null) {
            return new ChatScope(session.getId(), session.getTenantId(), session.getLandlordId(), session.getHouseId());
        }
        Contract contract = requireContract(tenantId, conversationId);
        return new ChatScope(contract.getId(), contract.getTenantId(), contract.getLandlordId(), contract.getHouseId());
    }

    public ApiResult<List<MessageVO>> messages(Long tenantId, String ignored, MessageListReqDTO request) {
        ChatScope scope = requireScope(tenantId, request.getSessionId());
        batchStore.flushPending();
        int count = Math.max(1, Math.min(request.getCount() == null ? 100 : request.getCount(),
                ChatEvidenceProvider.MAX_WINDOW));
        List<PrivateMessage> rows = messages.selectList(conversation(tenantId, scope.landlordId())
                .eq(PrivateMessage::getType, TEXT)
                .orderByDesc(PrivateMessage::getSeqNo).last("LIMIT " + count));
        return ApiResult.success(rows.stream().map(row -> {
            MessageVO vo = new MessageVO();
            vo.setMessageId(String.valueOf(row.getId()));
            vo.setConversationSeq(String.valueOf(row.getSeqNo()));
            vo.setSessionId(scope.id());
            vo.setFromId(row.getSendId());
            vo.setContent(row.getContent());
            vo.setType(row.getType());
            vo.setStatus(row.getStatus());
            vo.setCreateTime(row.getSendTime() == null ? null : row.getSendTime().getTime());
            return vo;
        }).toList());
    }

    /** Highest message sequence in the private chat, or 0 when empty. */
    public long latestSeq(Long tenantId, Long landlordId) {
        batchStore.flushPending();
        PrivateMessage latest = messages.selectOne(conversation(tenantId, landlordId)
                .orderByDesc(PrivateMessage::getSeqNo).last("LIMIT 1"));
        return latest == null || latest.getSeqNo() == null ? 0L : latest.getSeqNo();
    }

    /** Text and file messages sent after the given sequence. */
    public long countAfter(Long tenantId, Long landlordId, long seq) {
        batchStore.flushPending();
        Long count = messages.selectCount(conversation(tenantId, landlordId)
                .in(PrivateMessage::getType, TEXT, FILE).gt(PrivateMessage::getSeqNo, seq));
        return count == null ? 0L : count;
    }

    public List<PrivateMessage> fileMessages(Long tenantId, Long landlordId, int limit) {
        batchStore.flushPending();
        return messages.selectList(conversation(tenantId, landlordId).eq(PrivateMessage::getType, FILE)
                .orderByDesc(PrivateMessage::getSeqNo).last("LIMIT " + Math.max(1, Math.min(limit, 200))));
    }

    public PrivateMessage fileMessage(Long tenantId, Long landlordId, Long messageId) {
        batchStore.flushPending();
        PrivateMessage message = messages.selectOne(conversation(tenantId, landlordId)
                .eq(PrivateMessage::getId, messageId).eq(PrivateMessage::getType, FILE));
        if (message == null) throw new GlobalException("聊天文件不存在或已撤回");
        return message;
    }

    private LambdaQueryWrapper<PrivateMessage> conversation(Long tenantId, Long landlordId) {
        return new LambdaQueryWrapper<PrivateMessage>()
                .eq(PrivateMessage::getConvKey, ConvUtil.buildConvKey(tenantId, landlordId))
                .ne(PrivateMessage::getStatus, RECALLED);
    }

    public ApiResult<ConversationContextVO> context(String ignored, ConversationContextReqDTO request) {
        Contract contract = contracts.selectById(request.getSessionId());
        if (contract == null) throw new GlobalException("合同不存在");
        ConversationContextVO vo = new ConversationContextVO();
        vo.setSessionId(contract.getId());
        vo.setTenantUserId(contract.getTenantId());
        vo.setLandlordUserId(contract.getLandlordId());
        vo.setHouseId(contract.getHouseId());
        vo.setHousePublishId(contract.getHouseId());
        return ApiResult.success(vo);
    }
    /** Replies stay in a tenant-private store, never in the landlord conversation. */
    public ApiResult<MessageVO> sendAgentMessage(Long tenantId, String ignored, AgentMessageReqDTO request) {
        var binding = bindings.selectOne(new LambdaQueryWrapper<LegalAgentConversation>()
                .eq(LegalAgentConversation::getChatConversationId, request.getChatConversationId())
                .eq(LegalAgentConversation::getTenantId, tenantId).eq(LegalAgentConversation::getStatus, 1));
        if (binding == null) throw new GlobalException("法律助手会话不存在或无权访问");
        String requestId = request.getRequestId() == null ? UUID.randomUUID().toString() : request.getRequestId();
        jdbc.update("INSERT INTO legal_agent_reply (tenant_id, conversation_id, request_id, content) VALUES (?, ?, ?, ?) "
                + "ON DUPLICATE KEY UPDATE request_id=VALUES(request_id)", tenantId, request.getChatConversationId(), requestId, request.getContent());
        return ApiResult.success();
    }
}
