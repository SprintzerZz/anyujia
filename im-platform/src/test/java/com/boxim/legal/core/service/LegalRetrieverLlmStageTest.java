package com.boxim.legal.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.domain.entity.LegalSource;
import com.boxim.legal.core.domain.entity.LegalSourceChunk;
import com.boxim.legal.core.domain.model.LawPassage;
import com.boxim.legal.core.mapper.LegalSourceChunkMapper;
import com.boxim.legal.core.mapper.LegalSourceMapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LegalRetrieverLlmStageTest {
    private static final LocalDate AS_OF = LocalDate.of(2026, 1, 1);

    @BeforeAll
    static void initializeMybatisMetadata() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "test");
        TableInfoHelper.initTableInfo(assistant, LegalSource.class);
        TableInfoHelper.initTableInfo(assistant, LegalSourceChunk.class);
    }

    @Test
    void rewrittenQueryRecallsAPassageTheColloquialQueryMisses() {
        LegalAiProperties properties = new LegalAiProperties();
        var colloquial = retriever(properties, LegalQueryRewriter.NONE, LegalPassageReranker.NONE)
                .retrieve("钱都交了却拿不到钥匙", "CN", AS_OF, 3);
        properties.getRetrieval().setQueryRewriteEnabled(true);
        AtomicInteger rewrites = new AtomicInteger();
        LegalQueryRewriter rewriter = query -> {
            rewrites.incrementAndGet();
            return Optional.of("出租人交付租赁物");
        };
        var result = retriever(properties, rewriter, LegalPassageReranker.NONE)
                .retrieve("钱都交了却拿不到钥匙", "CN", AS_OF, 3);

        assertThat(colloquial).extracting(LawPassage::chunkId).doesNotContain(708L);
        assertThat(result).extracting(LawPassage::chunkId).contains(708L);
        assertThat(rewrites).hasValue(1);
    }

    @Test
    void rerankerOrderWinsAndUnrankedCandidatesAreKept() {
        LegalAiProperties properties = new LegalAiProperties();
        properties.getRetrieval().setLlmRerankEnabled(true);
        List<List<Long>> windows = new ArrayList<>();
        LegalPassageReranker reranker = (query, candidates) -> {
            List<Long> ids = candidates.stream().map(LawPassage::chunkId).toList();
            windows.add(ids);
            return Optional.of(List.of(ids.indexOf(722L)));
        };
        var result = retriever(properties, LegalQueryRewriter.NONE, reranker)
                .retrieve("出租人租赁物承租人", "CN", AS_OF, 3);

        assertThat(result.get(0).chunkId()).isEqualTo(722L);
        assertThat(result).hasSize(3);
        assertThat(windows).singleElement().satisfies(window -> assertThat(window).hasSize(3));
    }

    @Test
    void failedLlmStagesFallBackToTheLexicalRanking() {
        var lexical = retriever(new LegalAiProperties(), LegalQueryRewriter.NONE, LegalPassageReranker.NONE)
                .retrieve("出租人维修义务", "CN", AS_OF, 3);
        LegalAiProperties enabled = new LegalAiProperties();
        enabled.getRetrieval().setQueryRewriteEnabled(true);
        enabled.getRetrieval().setLlmRerankEnabled(true);
        var degraded = retriever(enabled, query -> Optional.empty(), (query, candidates) -> Optional.empty())
                .retrieve("出租人维修义务", "CN", AS_OF, 3);

        assertThat(degraded).extracting(LawPassage::chunkId)
                .containsExactlyElementsOf(lexical.stream().map(LawPassage::chunkId).toList());
    }

    @Test
    void explicitArticleQuestionsAndBatchQueriesSkipTheModel() {
        LegalAiProperties properties = new LegalAiProperties();
        properties.getRetrieval().setQueryRewriteEnabled(true);
        properties.getRetrieval().setLlmRerankEnabled(true);
        LegalQueryRewriter forbidden = query -> {
            throw new AssertionError("model must not be called");
        };
        LegalPassageReranker forbiddenRerank = (query, candidates) -> {
            throw new AssertionError("model must not be called");
        };
        var retriever = retriever(properties, forbidden, forbiddenRerank);

        assertThat(retriever.retrieve("民法典第712条", "CN", AS_OF, 3)).isNotEmpty();
        assertThat(retriever.retrieveBatch(Map.of("risk", "出租人维修义务"), "CN", AS_OF, 3).get("risk")).isNotEmpty();
    }

    @Test
    void reorderAndFusionNeverDropOrDuplicateAPassage() {
        List<LawPassage> candidates = List.of(passage(1L), passage(2L), passage(3L));
        assertThat(LegalKnowledgeRetriever.reorder(candidates, List.of(2, 2, 7, -1)))
                .extracting(LawPassage::chunkId).containsExactly(3L, 1L, 2L);
        assertThat(LegalKnowledgeRetriever.fuseByRank(List.of(passage(1L), passage(2L)),
                List.of(passage(2L), passage(3L)), 2)).extracting(LawPassage::chunkId).containsExactly(2L, 1L);
    }

    private static LegalKnowledgeRetriever retriever(LegalAiProperties properties, LegalQueryRewriter rewriter,
                                                     LegalPassageReranker reranker) {
        LegalSourceMapper sources = mock(LegalSourceMapper.class);
        LegalSourceChunkMapper chunks = mock(LegalSourceChunkMapper.class);
        LegalSource source = new LegalSource();
        source.setId(1L);
        source.setTitle("中华人民共和国民法典");
        source.setRegionCode("GLOBAL");
        source.setEffectiveFrom(LocalDate.of(2021, 1, 1));
        when(sources.selectList(any())).thenReturn(List.of(source));
        when(chunks.selectList(any())).thenReturn(List.of(
                chunk(708L, "第七百零八条", "出租人应当按照约定将租赁物交付承租人，并在租赁期限内保持租赁物符合约定的用途。"),
                chunk(712L, "第七百一十二条", "出租人应当履行租赁物的维修义务，但是当事人另有约定的除外。"),
                chunk(722L, "第七百二十二条", "承租人无正当理由未支付或者迟延支付租金的，出租人可以请求承租人在合理期限内支付。")));
        return new LegalKnowledgeRetriever(sources, chunks, text -> Optional.empty(), properties, new ObjectMapper(),
                new HybridLegalRanker(properties), rewriter, reranker);
    }

    private static LegalSourceChunk chunk(long id, String article, String text) {
        LegalSourceChunk chunk = new LegalSourceChunk();
        chunk.setId(id);
        chunk.setSourceId(1L);
        chunk.setArticleNumber(article);
        chunk.setChunkText(text);
        return chunk;
    }

    private static LawPassage passage(long id) {
        return new LawPassage(id, 1L, "t", "第" + id + "条", "x", null, 0D);
    }
}
