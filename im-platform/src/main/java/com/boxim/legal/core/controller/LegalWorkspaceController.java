package com.boxim.legal.core.controller;

import com.boxim.legal.api.domain.dto.AssessmentStartReqDTO;
import com.boxim.legal.api.domain.dto.LegalAgentBindReqDTO;
import com.boxim.legal.api.domain.dto.LegalChatPrepareReqDTO;
import com.boxim.legal.api.domain.vo.AssessmentJobVO;
import com.boxim.legal.api.domain.vo.ContractVO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.domain.entity.LegalChatSession;
import com.boxim.legal.core.domain.entity.LegalContract;
import com.boxim.legal.core.mapper.LegalChatSessionMapper;
import com.boxim.legal.core.mapper.LegalContractMapper;
import com.boxim.legal.core.service.*;
import com.bx.implatform.entity.Contract;
import com.bx.implatform.mapper.ContractMapper;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import com.bx.implatform.session.SessionContext;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@RestController
@RequestMapping("/legal/workspace")
@RequiredArgsConstructor
public class LegalWorkspaceController {
    private final ContractMapper rentContracts;
    private final LegalChatGateway chat;
    private final LegalContractMapper legalContracts;
    private final LegalAgentConversationService conversations;
    private final JdbcTemplate jdbc;
    private final LegalAgentTaskService tasks;
    private final LegalAssessmentService assessments;
    private final LegalChatSessionService chatSessions;
    private final LegalChatSessionMapper chatSessionMapper;

    @GetMapping("/assessments/{conversationId}/latest")
    public Result<AssessmentJobVO> latestAssessment(@PathVariable Long conversationId) {
        Long tenantId = SessionContext.getSession().getUserId();
        chat.requireScope(tenantId, conversationId);
        List<Long> ids = jdbc.queryForList("SELECT j.id FROM legal_assessment_job j JOIN legal_contract c "
                + "ON c.id=j.contract_id AND c.tenant_id=j.tenant_id "
                + "WHERE j.tenant_id=? AND c.conversation_id=? ORDER BY j.id DESC LIMIT 1",
                Long.class, tenantId, conversationId);
        return ResultUtils.success(ids.isEmpty() ? null : assessments.get(tenantId, ids.get(0)));
    }

    @GetMapping("/history/{conversationId}")
    public Result<List<com.boxim.legal.api.domain.vo.LegalAgentTaskVO>> history(@PathVariable Long conversationId) {
        Long tenantId = SessionContext.getSession().getUserId();
        chat.requireScope(tenantId, conversationId);
        List<Long> ids = jdbc.queryForList("SELECT t.id FROM legal_agent_task t JOIN legal_agent_conversation c "
                + "ON c.chat_conversation_id=t.chat_conversation_id AND c.tenant_id=t.tenant_id "
                + "WHERE t.tenant_id=? AND c.landlord_conversation_id=? ORDER BY t.id DESC LIMIT 20",
                Long.class, tenantId, conversationId);
        return ResultUtils.success(ids.stream().map(id -> tasks.get(tenantId, id)).toList());
    }

    @GetMapping("/contracts")
    public Result<List<Map<String, String>>> contracts() {
        Long tenantId = SessionContext.getSession().getUserId();
        var rows = rentContracts.selectList(new LambdaQueryWrapper<Contract>()
                .eq(Contract::getTenantId, tenantId).orderByDesc(Contract::getId).last("LIMIT 100"));
        return ResultUtils.success(rows.stream().map(this::rentContractItem).toList());
    }

    @PostMapping("/contracts/{rentContractId}/prepare")
    @Transactional(rollbackFor = Exception.class)
    public Result<Map<String, String>> prepare(@PathVariable Long rentContractId) {
        Long tenantId = SessionContext.getSession().getUserId();
        Contract rent = chat.requireContract(tenantId, rentContractId);
        ContractVO legal = chatSessions.registerRentContract(tenantId, rent, rentContractId);
        return ResultUtils.success(bindOwned(tenantId, legal.getContractId()));
    }

    @PostMapping("/bind/{legalContractId}")
    public Result<Map<String, String>> bind(@PathVariable Long legalContractId) {
        return ResultUtils.success(bindOwned(SessionContext.getSession().getUserId(), legalContractId));
    }

    /** Assistant state for the private chat with {@code peerId}, as seen by the current user. */
    @GetMapping("/chat/{peerId}")
    public Result<Map<String, Object>> chatState(@PathVariable Long peerId) {
        Long tenantId = SessionContext.getSession().getUserId();
        LegalChatSession session = chatSessions.open(tenantId, peerId);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("sessionId", String.valueOf(session.getId()));
        state.put("houseLinked", session.getHouseId() != null);
        state.put("analyzedAt", session.getAnalyzedAt() == null ? null
                : session.getAnalyzedAt().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        state.put("newMessageCount", chatSessions.newMessages(tenantId, session));
        LegalContract current = session.getContractId() == null ? null
                : legalContracts.selectOne(new LambdaQueryWrapper<LegalContract>()
                .eq(LegalContract::getId, session.getContractId()).eq(LegalContract::getTenantId, tenantId));
        state.put("current", current == null ? null : currentItem(current, session.getSourceKey()));
        List<Long> jobs = current == null ? List.of() : jdbc.queryForList(
                "SELECT id FROM legal_assessment_job WHERE tenant_id=? AND contract_id=? ORDER BY id DESC LIMIT 1",
                Long.class, tenantId, current.getId());
        state.put("assessment", jobs.isEmpty() ? null : assessments.get(tenantId, jobs.get(0)));
        state.put("files", chatSessions.files(tenantId, session));
        state.put("rentContracts", chatSessions.rentContracts(tenantId, peerId).stream()
                .map(this::rentContractItem).toList());
        return ResultUtils.success(state);
    }

    /** Selects what the assistant reviews (chat only, a chat file or a platform contract) without analysing yet. */
    @PostMapping("/chat/{peerId}/prepare")
    @Transactional(rollbackFor = Exception.class)
    public Result<Map<String, String>> prepareChat(@PathVariable Long peerId,
                                                   @RequestBody @Valid LegalChatPrepareReqDTO request) {
        Long tenantId = SessionContext.getSession().getUserId();
        LegalChatSession session = chatSessions.open(tenantId, peerId);
        return ResultUtils.success(selectSource(tenantId, session, request));
    }

    @PostMapping("/chat/{peerId}/analyze")
    @Transactional(rollbackFor = Exception.class)
    public Result<Map<String, Object>> analyzeChat(@PathVariable Long peerId,
                                                   @RequestBody @Valid LegalChatPrepareReqDTO request) {
        Long tenantId = SessionContext.getSession().getUserId();
        LegalChatSession session = chatSessions.open(tenantId, peerId);
        Map<String, String> binding = selectSource(tenantId, session, request);
        AssessmentStartReqDTO start = new AssessmentStartReqDTO();
        start.setContractId(Long.valueOf(binding.get("contractId")));
        start.setRequestId(request.getRequestId() == null || request.getRequestId().isBlank()
                ? UUID.randomUUID().toString() : request.getRequestId());
        AssessmentJobVO job = assessments.start(tenantId, start);
        chatSessions.markAnalyzed(tenantId, session);
        Map<String, Object> result = new LinkedHashMap<>(binding);
        result.put("assessment", job);
        return ResultUtils.success(result);
    }

    private Map<String, String> selectSource(Long tenantId, LegalChatSession session, LegalChatPrepareReqDTO request) {
        ContractVO legal = switch (request.getSource()) {
            case "CHAT_FILE" -> {
                if (request.getMessageId() == null) throw new GlobalException("请选择聊天中的合同文件");
                yield chatSessions.registerChatFile(tenantId, session, request.getMessageId());
            }
            case "RENT_CONTRACT" -> {
                if (request.getRentContractId() == null) throw new GlobalException("请选择平台合同");
                Contract rent = chat.requireContract(tenantId, request.getRentContractId());
                if (!Objects.equals(rent.getLandlordId(), session.getLandlordId())) {
                    throw new GlobalException("该合同不属于当前聊天对象");
                }
                yield chatSessions.registerRentContract(tenantId, rent, session.getId());
            }
            default -> chatSessions.registerChatOnly(tenantId, session);
        };
        Map<String, String> binding = bindOwned(tenantId, legal.getContractId());
        session.setContractId(legal.getContractId());
        session.setSourceKey(switch (request.getSource()) {
            case "CHAT_FILE" -> "CHAT_FILE:" + request.getMessageId();
            case "RENT_CONTRACT" -> "RENT_CONTRACT:" + request.getRentContractId();
            default -> "CHAT_ONLY";
        });
        chatSessionMapper.updateById(session);
        return binding;
    }

    private Map<String, String> bindOwned(Long tenantId, Long legalContractId) {
        LegalContract contract = legalContracts.selectOne(new LambdaQueryWrapper<LegalContract>()
                .eq(LegalContract::getId, legalContractId).eq(LegalContract::getTenantId, tenantId));
        if (contract == null) throw new GlobalException("合同不存在或无权访问");
        chat.requireScope(tenantId, contract.getConversationId());
        LegalAgentBindReqDTO request = new LegalAgentBindReqDTO();
        request.setTenantId(tenantId);
        request.setContractId(legalContractId);
        request.setChatConversationId(legalContractId);
        request.setLandlordConversationId(contract.getConversationId());
        conversations.bind(request);
        return Map.of("contractId", String.valueOf(legalContractId), "chatConversationId", String.valueOf(legalContractId));
    }

    private Map<String, Object> currentItem(LegalContract contract, String sourceKey) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("sourceKey", sourceKey);
        item.put("contractId", String.valueOf(contract.getId()));
        item.put("chatConversationId", String.valueOf(contract.getId()));
        item.put("filename", contract.getOriginalFilename());
        item.put("documentType", contract.getDocumentType());
        return item;
    }

    private Map<String, String> rentContractItem(Contract c) {
        return Map.of("id", String.valueOf(c.getId()), "title", c.getContractNo() + " · " + c.getHouseAddress(),
                "status", String.valueOf(c.getStatus()));
    }

    @GetMapping("/replies/{conversationId}")
    public Result<List<Map<String, Object>>> replies(@PathVariable Long conversationId) {
        Long tenantId = SessionContext.getSession().getUserId();
        var binding = conversations.findByChatConversationId(conversationId);
        if (binding == null || !tenantId.equals(binding.getTenantId())) throw new GlobalException("无权访问法律助手会话");
        return ResultUtils.success(jdbc.queryForList("SELECT CAST(id AS CHAR) id, content, created_at createdAt "
                + "FROM legal_agent_reply WHERE tenant_id=? AND conversation_id=? ORDER BY id DESC LIMIT 100", tenantId, conversationId));
    }
}
