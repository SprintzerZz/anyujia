package com.boxim.legal.core.service;

import com.boxim.legal.api.domain.dto.LegalAnswerReqDTO;
import com.boxim.legal.api.domain.vo.LegalAnswerVO;
import com.boxim.legal.api.domain.vo.LegalCitationVO;
import com.boxim.legal.core.domain.model.LawPassage;
import com.boxim.legal.core.domain.model.LegalAnswerGeneration;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class LegalAnswerService {
    private static final String DISCLAIMER = "本回答仅提供一般法律信息和风险提示，不替代律师针对具体事实提供的法律意见。";
    private final LegalKnowledgeRetriever retriever;
    private final LegalAnswerGenerator answerGenerator;
    private final LegalQueryRouter queryRouter;

    @Autowired
    public LegalAnswerService(LegalKnowledgeRetriever retriever, LegalAnswerGenerator answerGenerator,
                              LegalQueryRouter queryRouter) {
        this.retriever = retriever;
        this.answerGenerator = answerGenerator;
        this.queryRouter = queryRouter;
    }

    public LegalAnswerService(LegalKnowledgeRetriever retriever, LegalAnswerGenerator answerGenerator) {
        this(retriever, answerGenerator, new LegalQueryRouter());
    }

    public LegalAnswerVO answer(LegalAnswerReqDTO request) {
        long started = System.nanoTime();
        LocalDate asOfDate = request.getAsOfDate() == null || request.getAsOfDate().isBlank()
                ? LocalDate.now() : LocalDate.parse(request.getAsOfDate());
        int limit = request.getLimit() == null ? 5 : request.getLimit();
        long retrievalStarted = System.nanoTime();
        // An explicit article that exists in the knowledge base is in scope even without rental keywords.
        List<LawPassage> articlePassages = retriever.retrieveArticles(request.getQuery(), request.getRegionCode(),
                asOfDate, limit);
        if (articlePassages.isEmpty() && !queryRouter.isRentalQuestion(request.getQuery())) {
            return LegalAnswerVO.builder()
                    .answer("该问题不属于当前住房租赁法律知识库的覆盖范围，无法依据本知识库作答。请改用对应领域的法律资料或咨询专业人士。")
                    .citations(List.of())
                    .mode("OUT_OF_SCOPE")
                    .aiGenerated(false)
                    .degraded(false)
                    .retrievalMillis(0L)
                    .generationMillis(0L)
                    .elapsedMillis(elapsed(started))
                    .disclaimer(DISCLAIMER)
                    .build();
        }
        List<LawPassage> passages = articlePassages.isEmpty()
                ? retriever.retrieve(request.getQuery(), request.getRegionCode(), asOfDate, limit)
                : articlePassages;
        long retrievalMillis = elapsed(retrievalStarted);
        long generationStarted = System.nanoTime();
        LegalAnswerGeneration generation = answerGenerator.generate(request.getQuery(), passages);
        long generationMillis = elapsed(generationStarted);
        LinkedHashSet<Integer> allowedIndexes = new LinkedHashSet<>();
        if (generation.citationIndexes() != null) {
            generation.citationIndexes().stream()
                    .filter(index -> index != null && index >= 1 && index <= passages.size())
                    .forEach(allowedIndexes::add);
        }
        List<LegalCitationVO> citations = allowedIndexes.stream()
                .map(index -> citation(index, passages.get(index - 1)))
                .toList();
        return LegalAnswerVO.builder()
                .answer(generation.answer())
                .citations(citations)
                .mode(generation.mode())
                .aiGenerated(generation.aiGenerated())
                .degraded(generation.degraded())
                .retrievalMillis(retrievalMillis)
                .generationMillis(generationMillis)
                .elapsedMillis(elapsed(started))
                .disclaimer(DISCLAIMER)
                .build();
    }

    private LegalCitationVO citation(int index, LawPassage passage) {
        return LegalCitationVO.builder()
                .index(index)
                .chunkId(passage.chunkId())
                .sourceId(passage.sourceId())
                .title(passage.title())
                .articleNumber(passage.articleNumber())
                .quote(passage.text())
                .sourceUrl(passage.sourceUrl())
                .build();
    }

    private long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000L;
    }
}
