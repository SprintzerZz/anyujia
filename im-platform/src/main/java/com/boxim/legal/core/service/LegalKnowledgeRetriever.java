package com.boxim.legal.core.service;

import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.domain.entity.LegalSource;
import com.boxim.legal.core.domain.entity.LegalSourceChunk;
import com.boxim.legal.core.domain.model.LawPassage;
import com.boxim.legal.core.mapper.LegalSourceChunkMapper;
import com.boxim.legal.core.mapper.LegalSourceMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class LegalKnowledgeRetriever {
    private static final int MAX_EXACT_ARTICLE_CHUNKS = 200;
    private static final int QUERY_FUSION_RRF_K = 60;
    private final LegalSourceMapper sourceMapper;
    private final LegalSourceChunkMapper chunkMapper;
    private final LegalEmbeddingClient embeddingClient;
    private final LegalAiProperties properties;
    private final ObjectMapper objectMapper;
    private final HybridLegalRanker ranker;
    private final LegalQueryRewriter queryRewriter;
    private final LegalPassageReranker passageReranker;

    public LegalKnowledgeRetriever(LegalSourceMapper sourceMapper, LegalSourceChunkMapper chunkMapper,
                                   LegalEmbeddingClient embeddingClient, LegalAiProperties properties,
                                   ObjectMapper objectMapper, HybridLegalRanker ranker) {
        this(sourceMapper, chunkMapper, embeddingClient, properties, objectMapper, ranker,
                LegalQueryRewriter.NONE, LegalPassageReranker.NONE);
    }

    @Autowired
    public LegalKnowledgeRetriever(LegalSourceMapper sourceMapper, LegalSourceChunkMapper chunkMapper,
                                   LegalEmbeddingClient embeddingClient, LegalAiProperties properties,
                                   ObjectMapper objectMapper, HybridLegalRanker ranker,
                                   LegalQueryRewriter queryRewriter, LegalPassageReranker passageReranker) {
        this.sourceMapper = sourceMapper;
        this.chunkMapper = chunkMapper;
        this.embeddingClient = embeddingClient;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.ranker = ranker;
        this.queryRewriter = queryRewriter;
        this.passageReranker = passageReranker;
    }

    public List<LawPassage> retrieve(String query, String regionCode, LocalDate asOfDate, int limit) {
        Map<String, String> singleQuery = new LinkedHashMap<>();
        singleQuery.put("single", query);
        return retrieveBatch(singleQuery, regionCode, asOfDate, limit, true)
                .getOrDefault("single", List.of());
    }

    public Map<String, List<LawPassage>> retrieveBatch(Map<String, String> queries, String regionCode,
                                                       LocalDate asOfDate, int limit) {
        return retrieveBatch(queries, regionCode, asOfDate, limit, false);
    }

    private Map<String, List<LawPassage>> retrieveBatch(Map<String, String> queries, String regionCode,
                                                        LocalDate asOfDate, int limit, boolean userQuestion) {
        if (queries == null || queries.isEmpty()) {
            return Map.of();
        }
        Map<String, List<LawPassage>> result = new LinkedHashMap<>();
        queries.keySet().forEach(key -> result.put(key, List.of()));
        Map<Long, LegalSource> eligible = eligibleSources(regionCode, asOfDate);
        if (eligible.isEmpty()) {
            return result;
        }
        List<String> queryTexts = new ArrayList<>(queries.values());
        List<Optional<double[]>> queryVectors = properties.getVector().isEnabled()
                ? embeddingClient.embedBatch(queryTexts)
                : queryTexts.stream().map(ignored -> Optional.<double[]>empty()).toList();
        boolean useVector = queryVectors.stream().anyMatch(Optional::isPresent);
        int maxCandidates = properties.getRetrieval().getMaxChunkCandidates();
        List<LegalSourceChunk> chunks = chunkMapper.selectList(chunkQuery(eligible.keySet(), useVector)
                .orderByAsc(LegalSourceChunk::getId)
                .last("LIMIT " + maxCandidates));
        if (properties.getRetrieval().isArticleEnabled()) {
            chunks = withRequestedArticles(chunks, queries.values(), eligible.keySet(), useVector);
        }
        Map<Long, double[]> chunkVectors = useVector
                ? chunks.stream().collect(Collectors.toMap(LegalSourceChunk::getId,
                        chunk -> parseVector(chunk.getEmbeddingJson())))
                : Map.of();
        int queryIndex = 0;
        for (Map.Entry<String, String> queryEntry : queries.entrySet()) {
            Optional<double[]> queryVector = queryIndex < queryVectors.size()
                    ? queryVectors.get(queryIndex) : Optional.empty();
            Map<Long, Double> vectorScores = vectorScores(queryVector, chunks, chunkVectors);
            result.put(queryEntry.getKey(), userQuestion
                    ? rankUserQuestion(queryEntry.getValue(), eligible, chunks, vectorScores, limit)
                    : ranker.rank(queryEntry.getValue(), eligible, chunks, vectorScores, limit));
            queryIndex++;
        }
        return result;
    }

    /**
     * Multi-query retrieval plus optional LLM rerank. Every LLM step degrades to the lexical result on failure,
     * and explicit article lookups skip them because the exact-article channel already answers those.
     */
    private List<LawPassage> rankUserQuestion(String query, Map<Long, LegalSource> eligible,
                                              List<LegalSourceChunk> chunks, Map<Long, Double> vectorScores,
                                              int limit) {
        LegalAiProperties.Retrieval config = properties.getRetrieval();
        boolean llmEligible = (config.isQueryRewriteEnabled() || config.isLlmRerankEnabled())
                && LegalArticleReference.extract(query).isEmpty();
        if (!llmEligible) {
            return ranker.rank(query, eligible, chunks, vectorScores, limit);
        }
        int finalLimit = Math.max(1, Math.min(limit, 10));
        int depth = config.isLlmRerankEnabled() ? Math.max(finalLimit, config.getLlmRerankCandidates()) : finalLimit;
        List<LawPassage> fused = ranker.candidates(query, eligible, chunks, vectorScores, depth);
        Optional<String> rewritten = config.isQueryRewriteEnabled() ? queryRewriter.rewrite(query) : Optional.empty();
        if (rewritten.isPresent() && !rewritten.get().equals(query)) {
            fused = fuseByRank(fused, ranker.candidates(rewritten.get(), eligible, chunks, Map.of(), depth), depth);
        }
        if (config.isLlmRerankEnabled()) {
            List<LawPassage> window = fused;
            fused = passageReranker.rerank(query, window).map(order -> reorder(window, order)).orElse(window);
        }
        return fused.stream().limit(finalLimit).toList();
    }

    /** Equal-weight RRF over the original and rewritten query lists. */
    static List<LawPassage> fuseByRank(List<LawPassage> first, List<LawPassage> second, int depth) {
        Map<Long, LawPassage> passages = new LinkedHashMap<>();
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (List<LawPassage> list : List.of(first, second)) {
            for (int i = 0; i < list.size(); i++) {
                LawPassage passage = list.get(i);
                passages.putIfAbsent(passage.chunkId(), passage);
                scores.merge(passage.chunkId(), 1D / (QUERY_FUSION_RRF_K + i + 1D), Double::sum);
            }
        }
        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(depth)
                .map(entry -> {
                    LawPassage passage = passages.get(entry.getKey());
                    return new LawPassage(passage.chunkId(), passage.sourceId(), passage.title(),
                            passage.articleNumber(), passage.text(), passage.sourceUrl(), entry.getValue());
                })
                .toList();
    }

    /** Model-ranked candidates first, then the rest in their previous order; never drops or invents a passage. */
    static List<LawPassage> reorder(List<LawPassage> candidates, List<Integer> order) {
        List<LawPassage> result = new ArrayList<>(candidates.size());
        Set<Integer> used = new LinkedHashSet<>();
        for (Integer index : order) {
            if (index != null && index >= 0 && index < candidates.size() && used.add(index)) {
                result.add(candidates.get(index));
            }
        }
        for (int i = 0; i < candidates.size(); i++) {
            if (!used.contains(i)) {
                result.add(candidates.get(i));
            }
        }
        return result;
    }

    /**
     * Exact lookup of the articles named in the query ("民法典第710条"), skipping the broad candidate scan.
     * Only sources named in the query are used when the query names any; results follow the query's article order.
     */
    public List<LawPassage> retrieveArticles(String query, String regionCode, LocalDate asOfDate, int limit) {
        List<Integer> articles = new ArrayList<>(LegalArticleReference.extract(query));
        if (articles.isEmpty()) {
            return List.of();
        }
        Map<Long, LegalSource> eligible = eligibleSources(regionCode, asOfDate);
        Map<Long, LegalSource> named = eligible.values().stream()
                .filter(source -> LegalArticleReference.titleMentioned(query, source.getTitle()))
                .collect(Collectors.toMap(LegalSource::getId, Function.identity(),
                        (left, right) -> left, LinkedHashMap::new));
        Map<Long, LegalSource> scope = named.isEmpty() ? eligible : named;
        if (scope.isEmpty()) {
            return List.of();
        }
        Set<String> labels = new LinkedHashSet<>();
        articles.forEach(number -> labels.addAll(LegalArticleReference.labels(number)));
        List<Long> sourceOrder = new ArrayList<>(scope.keySet());
        return chunkMapper.selectList(chunkQuery(scope.keySet(), false)
                        .in(LegalSourceChunk::getArticleNumber, labels)
                        .orderByAsc(LegalSourceChunk::getId)
                        .last("LIMIT " + MAX_EXACT_ARTICLE_CHUNKS)).stream()
                .filter(chunk -> scope.containsKey(chunk.getSourceId()))
                .sorted(Comparator
                        .comparingInt((LegalSourceChunk chunk) -> articles.indexOf(
                                LegalArticleReference.numberOf(chunk.getArticleNumber())))
                        .thenComparingInt(chunk -> sourceOrder.indexOf(chunk.getSourceId()))
                        .thenComparingInt(chunk -> chunk.getChunkIndex() == null ? 0 : chunk.getChunkIndex()))
                .limit(Math.max(1, Math.min(limit, 10)))
                .map(chunk -> {
                    LegalSource source = scope.get(chunk.getSourceId());
                    return new LawPassage(chunk.getId(), source.getId(), source.getTitle(), chunk.getArticleNumber(),
                            chunk.getChunkText(), source.getSourceUrl(), 1D);
                })
                .toList();
    }

    private Map<Long, LegalSource> eligibleSources(String regionCode, LocalDate asOfDate) {
        String region = regionCode == null || regionCode.isBlank() ? "GLOBAL" : regionCode.toUpperCase(Locale.ROOT);
        LocalDate date = asOfDate == null ? LocalDate.now() : asOfDate;
        List<LegalSource> sources = sourceMapper.selectList(new LambdaQueryWrapper<LegalSource>()
                .eq(LegalSource::getStatus, 1));
        // When multiple effective versions overlap, prefer the newest version
        // for the same title and region; keep different statutes independent.
        Map<String, LegalSource> latestByTitle = new LinkedHashMap<>();
        sources.stream().filter(source -> isEligible(source, region, date))
                .forEach(source -> latestByTitle.merge(versionKey(source), source, this::newerVersion));
        return latestByTitle.values().stream().collect(Collectors.toMap(
                LegalSource::getId, Function.identity(), (left, right) -> left, LinkedHashMap::new));
    }

    private LambdaQueryWrapper<LegalSourceChunk> chunkQuery(Set<Long> sourceIds, boolean withEmbedding) {
        LambdaQueryWrapper<LegalSourceChunk> query = new LambdaQueryWrapper<LegalSourceChunk>()
                .in(LegalSourceChunk::getSourceId, sourceIds);
        if (!withEmbedding) {
            query.select(LegalSourceChunk::getId, LegalSourceChunk::getSourceId,
                    LegalSourceChunk::getChunkIndex, LegalSourceChunk::getArticleNumber,
                    LegalSourceChunk::getChunkText);
        }
        return query;
    }

    /**
     * The candidate window is capped, so an explicitly requested article ("第710条") can fall outside it;
     * fetch those rows by label so exact references are always rankable.
     */
    private List<LegalSourceChunk> withRequestedArticles(List<LegalSourceChunk> chunks, Collection<String> queries,
                                                         Set<Long> sourceIds, boolean withEmbedding) {
        Set<String> labels = new LinkedHashSet<>();
        queries.forEach(query -> LegalArticleReference.extract(query)
                .forEach(number -> labels.addAll(LegalArticleReference.labels(number))));
        if (labels.isEmpty()) {
            return chunks;
        }
        List<LegalSourceChunk> exact = chunkMapper.selectList(chunkQuery(sourceIds, withEmbedding)
                .in(LegalSourceChunk::getArticleNumber, labels)
                .last("LIMIT " + MAX_EXACT_ARTICLE_CHUNKS));
        if (exact.isEmpty()) {
            return chunks;
        }
        Map<Long, LegalSourceChunk> merged = new LinkedHashMap<>();
        chunks.forEach(chunk -> merged.put(chunk.getId(), chunk));
        exact.forEach(chunk -> merged.putIfAbsent(chunk.getId(), chunk));
        return new ArrayList<>(merged.values());
    }

    private Map<Long, Double> vectorScores(Optional<double[]> queryVector, List<LegalSourceChunk> chunks,
                                           Map<Long, double[]> chunkVectors) {
        if (queryVector.isEmpty()) {
            return Map.of();
        }
        double[] vector = queryVector.get();
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (LegalSourceChunk chunk : chunks) {
            double[] chunkVector = chunkVectors.getOrDefault(chunk.getId(), new double[0]);
            if (chunkVector.length == 0 || chunkVector.length != vector.length) {
                continue;
            }
            double similarity = cosine(vector, chunkVector);
            if (similarity > 0D) {
                scores.put(chunk.getId(), similarity);
            }
        }
        return scores;
    }

    private double cosine(double[] left, double[] right) {
        if (left.length == 0 || left.length != right.length) {
            return 0D;
        }
        double dot = 0D;
        double leftNorm = 0D;
        double rightNorm = 0D;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        return leftNorm == 0D || rightNorm == 0D ? 0D : dot / Math.sqrt(leftNorm * rightNorm);
    }

    private boolean isEligible(LegalSource source, String region, LocalDate date) {
        boolean regionMatches = "GLOBAL".equalsIgnoreCase(source.getRegionCode())
                || region.equalsIgnoreCase(source.getRegionCode());
        return regionMatches && !source.getEffectiveFrom().isAfter(date)
                && (source.getEffectiveTo() == null || !source.getEffectiveTo().isBefore(date));
    }

    private String versionKey(LegalSource source) {
        return source.getRegionCode() + "|" + source.getTitle();
    }

    private LegalSource newerVersion(LegalSource left, LegalSource right) {
        if (left.getEffectiveFrom() == null) {
            return right;
        }
        if (right.getEffectiveFrom() == null) {
            return left;
        }
        return right.getEffectiveFrom().isAfter(left.getEffectiveFrom()) ? right : left;
    }

    private double[] parseVector(String json) {
        if (json == null || json.isBlank()) {
            return new double[0];
        }
        try {
            return objectMapper.readValue(json, double[].class);
        } catch (Exception ex) {
            return new double[0];
        }
    }

}
