package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.boxim.legal.api.domain.dto.LegalAgentAnswerReqDTO;
import com.boxim.legal.chat.feign.LegalChatGateway;
import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.domain.entity.LegalAgentConversation;
import com.boxim.legal.core.domain.entity.LegalContract;
import com.boxim.legal.core.domain.entity.LegalRiskItem;
import com.boxim.legal.core.domain.model.LawPassage;
import com.boxim.legal.core.domain.model.LegalAnswerGeneration;
import com.boxim.legal.core.mapper.LegalContractMapper;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LegalAgentServiceRoutingTest {
    private static final LawPassage ARTICLE = new LawPassage(1L, 2L, "中华人民共和国民法典", "第七百一十条",
            "承租人按照约定的方法使用租赁物，致使租赁物受到损耗的，不承担赔偿责任。", "https://www.gov.cn", 1D);
    private static final LawPassage GENERAL = new LawPassage(3L, 2L, "中华人民共和国民法典", "第七百二十二条",
            "承租人无正当理由未支付租金的，出租人可以请求承租人在合理期限内支付。", "https://www.gov.cn", 0.5D);

    private LegalKnowledgeRetriever retriever;
    private LegalAnswerGenerator generator;
    private LegalContractFindingsService findings;
    private LegalAgentService service;

    @BeforeEach
    void setUp() {
        LegalAgentConversationService conversations = mock(LegalAgentConversationService.class);
        LegalContractMapper contracts = mock(LegalContractMapper.class);
        ChatEvidenceProvider chat = mock(ChatEvidenceProvider.class);
        RentalProductEvidenceProvider products = mock(RentalProductEvidenceProvider.class);
        LegalContractContextCompressor contractCompressor = mock(LegalContractContextCompressor.class);
        retriever = mock(LegalKnowledgeRetriever.class);
        generator = mock(LegalAnswerGenerator.class);
        findings = mock(LegalContractFindingsService.class);
        service = new LegalAgentService(conversations, contracts, chat, products, retriever, generator,
                contractCompressor, mock(LegalChatContextCompressor.class), mock(LegalAgentMemoryService.class),
                mock(LegalAgentHistoryCompressor.class), new LegalAgentContextVersionService(null),
                new LegalAiProperties(), mock(LegalChatGateway.class), new LegalConclusionSupportEvaluator(),
                new LegalQueryRouter(), findings);

        LegalAgentConversation binding = new LegalAgentConversation();
        binding.setTenantId(1L);
        binding.setChatConversationId(2L);
        binding.setLandlordConversationId(3L);
        binding.setContractId(4L);
        binding.setStatus(1);
        when(conversations.findByChatConversationId(2L)).thenReturn(binding);
        LegalContract contract = new LegalContract();
        contract.setId(4L);
        contract.setExtractedText("押金条款");
        when(contracts.selectOne(any())).thenReturn(contract);
        when(chat.freshMessages(1L, 3L, com.boxim.legal.core.service.ChatEvidenceProvider.MAX_WINDOW)).thenReturn(List.of());
        when(products.snapshot(1L, 3L)).thenReturn(Optional.empty());
        when(contractCompressor.build(eq(4L), any(), any(), anyInt())).thenReturn("合同片段");
        when(generator.generateGrounded(any(), any(), any()))
                .thenReturn(new LegalAnswerGeneration("承租人正常使用造成的损耗不承担赔偿责任。", List.of(1),
                        "GENERATIVE_RAG", true, false));
    }

    @Test
    void outOfScopeQuestionSkipsRetrievalGenerationAndReview() {
        var answer = service.answer(1L, request("帮我写周报"));

        assertThat(answer.getMode()).isEqualTo("OUT_OF_SCOPE");
        assertThat(answer.getCitations()).isEmpty();
        assertThat(answer.isReviewRequired()).isFalse();
        assertThat(answer.getEvidenceManifest()).containsEntry("route", "OUT_OF_SCOPE");
        verify(retriever, never()).retrieve(any(), any(), any(), anyInt());
        verify(retriever, never()).retrieveArticles(any(), any(), any(), anyInt());
        verify(generator, never()).generateGrounded(any(), any(), any());
    }

    @Test
    void articleQuestionUsesExactLookupWithoutBroadRetrieval() {
        when(retriever.retrieveArticles(eq("民法典第710条怎么规定"), any(), any(), anyInt()))
                .thenReturn(List.of(ARTICLE));

        var answer = service.answer(1L, request("民法典第710条怎么规定"));

        assertThat(answer.getCitations()).singleElement()
                .satisfies(citation -> assertThat(citation.getArticleNumber()).isEqualTo("第七百一十条"));
        assertThat(answer.getEvidenceManifest()).containsEntry("route", "ARTICLE_LOOKUP")
                .containsEntry("routeFallback", false);
        verify(retriever, never()).retrieve(any(), any(), any(), anyInt());
    }

    @Test
    void missingArticleFallsBackToGeneralRetrieval() {
        when(retriever.retrieveArticles(any(), any(), any(), anyInt())).thenReturn(List.of());
        when(retriever.retrieve(any(), any(), any(), anyInt())).thenReturn(List.of(GENERAL));

        var answer = service.answer(1L, request("民法典第9999条怎么规定"));

        assertThat(answer.getEvidenceManifest()).containsEntry("routeFallback", true);
        verify(retriever).retrieve(eq("民法典第9999条怎么规定"), any(), any(), anyInt());
    }

    @Test
    void contractClauseQuestionAddsLatestRuleFindingsToGrounding() {
        LegalRiskItem item = new LegalRiskItem();
        item.setId(77L);
        item.setRiskLevel("HIGH");
        item.setTitle("押金不予退还");
        item.setConclusion("约定押金一律不退，可能免除出租人返还义务");
        item.setEvidenceQuote("押金在任何情况下不予退还");
        when(findings.latestFindings(1L, 4L, 10)).thenReturn(List.of(item));
        when(retriever.retrieve(any(), any(), any(), anyInt())).thenReturn(List.of(GENERAL));

        var answer = service.answer(1L, request("合同第5条说押金不退合理吗"));

        ArgumentCaptor<String> grounding = ArgumentCaptor.forClass(String.class);
        verify(generator).generateGrounded(any(), any(), grounding.capture());
        assertThat(grounding.getValue()).contains("[rule_findings", "押金不予退还", "押金在任何情况下不予退还");
        assertThat(answer.getEvidenceManifest()).containsEntry("route", "CONTRACT_CLAUSE")
                .containsEntry("ruleFindingIds", List.of("77"));
    }

    private LegalAgentAnswerReqDTO request(String query) {
        LegalAgentAnswerReqDTO request = new LegalAgentAnswerReqDTO();
        request.setChatConversationId(2L);
        request.setQuery(query);
        return request;
    }
}
