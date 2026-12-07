package com.boxim.legal.core.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.domain.entity.LegalSource;
import com.boxim.legal.core.domain.entity.LegalSourceChunk;
import com.boxim.legal.core.mapper.LegalSourceMapper;
import com.boxim.legal.core.mapper.LegalSourceChunkMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

/** Explicitly invoked offline benchmark; does not start Spring or contact any service. */
class RetrievalEvaluationTest {
    record Question(String id, String query, String region, String asOf, String split,
                    boolean reviewed, Map<Long, Integer> relevance, String family,
                    String queryType, String rationale) {}
    record Dataset(String description, List<LegalSource> sources, List<LegalSourceChunk> chunks,
                   List<Question> questions) {}
    record Metrics(double recall, double hitRate, double mrr, double ndcg) {}

    static Metrics metrics(List<Long> ranking, Map<Long, Integer> labels, int k) {
        if (k < 1 || labels.isEmpty() || labels.values().stream().anyMatch(g -> g < 1 || g > 3)) {
            throw new IllegalArgumentException("K must be positive; relevance grades must be 1..3");
        }
        List<Long> unique = ranking.stream().distinct().limit(k).toList();
        int hits = 0;
        double rr = 0, dcg = 0;
        for (int i = 0; i < unique.size(); i++) {
            int grade = labels.getOrDefault(unique.get(i), 0);
            if (grade > 0) {
                hits++;
                if (rr == 0) rr = 1D / (i + 1);
                dcg += (Math.pow(2, grade) - 1) / log2(i + 2);
            }
        }
        List<Integer> ideal = labels.values().stream().sorted(Comparator.reverseOrder()).limit(k).toList();
        double idcg = 0;
        for (int i = 0; i < ideal.size(); i++) idcg += (Math.pow(2, ideal.get(i)) - 1) / log2(i + 2);
        return new Metrics((double) hits / labels.size(), hits > 0 ? 1 : 0, rr, dcg / idcg);
    }

    private static double log2(double x) { return Math.log(x) / Math.log(2); }

    @Test
    void ablationsIsolateIntentAndExplicitArticles() {
        LegalSource s = new LegalSource();
        s.setId(1L); s.setTitle("测试合同");
        LegalSourceChunk c = new LegalSourceChunk();
        c.setId(10L); c.setSourceId(1L); c.setArticleNumber("第四条");
        c.setChunkText("保证金应及时返还。");
        var sources = Map.of(1L, s);
        var chunks = List.of(c);
        assertTrue(new HybridLegalRanker(configuration("bm25")).rank("押金", sources, chunks, Map.of(), 4).isEmpty());
        assertEquals(1, new HybridLegalRanker(configuration("intent")).rank("押金", sources, chunks, Map.of(), 4).size());
        assertTrue(new HybridLegalRanker(configuration("intent")).rank("第4条", sources, chunks, Map.of(), 4).isEmpty());
        assertEquals(1, new HybridLegalRanker(configuration("article")).rank("第4条", sources, chunks, Map.of(), 4).size());
        LegalAiProperties p = configuration("bm25");
        double baseline = new HybridLegalRanker(p).rank("保证金", sources, chunks, Map.of(), 4).get(0).score();
        s.setIssuer("权威机关");
        assertEquals(baseline, new HybridLegalRanker(p).rank("保证金", sources, chunks, Map.of(), 4).get(0).score());
        p.getRetrieval().setRrfEnabled(true);
        assertEquals(1D / 61, new HybridLegalRanker(p).rank("保证金", sources, chunks, Map.of(), 4).get(0).score(), 1e-12);
        assertThrows(IllegalArgumentException.class, () -> configuration("vector"));
    }

    @Test
    void metricDefinitions() {
        Metrics m = metrics(List.of(99L, 1L, 1L, 2L), Map.of(1L, 3, 2L, 1), 3);
        assertEquals(1, m.recall());
        assertEquals(1, m.hitRate());
        assertEquals(0.5, m.mrr());
        assertEquals((7 / log2(3) + 1 / log2(4)) / (7 + 1 / log2(3)), m.ndcg(), 1e-12);
        assertEquals(new Metrics(0, 0, 0, 0), metrics(List.of(), Map.of(1L, 1), 4));
        assertEquals(0.5, metrics(List.of(1L), Map.of(1L, 1, 2L, 1), 4).recall());
        assertThrows(IllegalArgumentException.class, () -> metrics(List.of(), Map.of(), 4));
    }

    static LegalAiProperties configuration(String mode) {
        LegalAiProperties p = new LegalAiProperties();
        var r = p.getRetrieval();
        switch (mode) {
            case "bm25" -> { r.setIntentEnabled(false); r.setArticleEnabled(false); r.setRrfEnabled(false); r.setRerankEnabled(false); }
            case "intent" -> { r.setArticleEnabled(false); r.setRrfEnabled(false); r.setRerankEnabled(false); }
            case "article" -> { r.setRrfEnabled(false); r.setRerankEnabled(false); }
            case "article_rrf" -> r.setRerankEnabled(false);
            case "article_rerank" -> r.setRrfEnabled(false);
            case "hybrid" -> { }
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        }
        return p;
    }

    @Test
    void evaluate() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        String datasetPath = System.getProperty("legal.eval.dataset");
        byte[] bytes;
        if (datasetPath == null) {
            try (var input = getClass().getResourceAsStream("/legal-eval/template.json")) {
                bytes = Objects.requireNonNull(input).readAllBytes();
            }
        } else bytes = Files.readAllBytes(Path.of(datasetPath));
        Dataset data = json.readValue(bytes, Dataset.class);
        validate(data);
        int k = Integer.parseInt(System.getProperty("legal.eval.k", "4"));
        if (k < 1 || k > 10) throw new IllegalArgumentException("Production retriever supports K=1..10");
        String split = System.getProperty("legal.eval.split", "smoke");
        List<Question> questions = data.questions().stream().filter(q -> split.equals("all") || split.equals(q.split())).toList();
        if (questions.isEmpty()) throw new IllegalArgumentException("No questions for split: " + split);
        long unreviewed = questions.stream().filter(q -> !q.reviewed()).count();
        String status = reviewStatus(split, unreviewed, Boolean.getBoolean("legal.eval.allowUnreviewed"));
        var assistant = new MapperBuilderAssistant(new org.apache.ibatis.session.Configuration(), "eval");
        TableInfoHelper.initTableInfo(assistant, LegalSource.class);
        TableInfoHelper.initTableInfo(assistant, LegalSourceChunk.class);
        List<Object> details = new ArrayList<>();
        List<Object> configurations = new ArrayList<>();
        StringBuilder csv = new StringBuilder("mode,k,questions,recall_at_k,hit_rate_at_k,mrr_at_k,ndcg_at_k\n");
        StringBuilder slices = new StringBuilder("mode,query_type,k,questions,recall_at_k,hit_rate_at_k,mrr_at_k,ndcg_at_k\n");
        Map<String, String> rewrites = new java.util.concurrent.ConcurrentHashMap<>();
        LlmStages llm = null;
        for (String mode : System.getProperty("legal.eval.modes", "bm25,intent,article,hybrid").split(",")) {
            String[] parts = mode.trim().split("@")[0].split("\\+");
            LegalAiProperties p = configuration(parts[0]);
            applyOverrides(p, mode.trim());
            for (int i = 1; i < parts.length; i++) {
                switch (parts[i]) {
                    case "rewrite" -> p.getRetrieval().setQueryRewriteEnabled(true);
                    case "llmrerank" -> p.getRetrieval().setLlmRerankEnabled(true);
                    default -> throw new IllegalArgumentException("Unknown LLM stage: " + parts[i]);
                }
            }
            boolean usesLlm = parts.length > 1;
            if (usesLlm && llm == null) llm = LlmStages.fromEnvironment(json);
            if (usesLlm) llm.enable(p.getRetrieval());
            LegalSourceMapper sources = mock(LegalSourceMapper.class);
            LegalSourceChunkMapper chunks = mock(LegalSourceChunkMapper.class);
            when(sources.selectList(any())).thenReturn(data.sources().stream().filter(s -> Integer.valueOf(1).equals(s.getStatus())).toList());
            // Interpret only the two query shapes issued by retrieve(): source IN + optional article IN + LIMIT.
            when(chunks.selectList(any())).thenAnswer(invocation -> {
                LambdaQueryWrapper<LegalSourceChunk> w = invocation.getArgument(0);
                String sql = w.getCustomSqlSegment(); // materializes parameter bindings
                Collection<Object> params = w.getParamNameValuePairs().values();
                boolean exact = sql.toLowerCase(Locale.ROOT).contains("articlenumber in")
                        || sql.toLowerCase(Locale.ROOT).contains("article_number in");
                int limit = Integer.parseInt(sql.substring(sql.lastIndexOf("LIMIT ") + 6).trim());
                return data.chunks().stream().filter(c -> params.contains(c.getSourceId()))
                        .filter(c -> !exact || params.contains(c.getArticleNumber()))
                        .sorted(Comparator.comparing(LegalSourceChunk::getId)).limit(limit).toList();
            });
            LegalEmbeddingClient noNetwork = text -> { throw new AssertionError("Offline evaluation attempted embedding"); };
            LlmStages stages = llm;
            LegalQueryRewriter rewriter = !usesLlm ? LegalQueryRewriter.NONE : query -> {
                Optional<String> value = stages.rewriter().rewrite(query);
                rewrites.put(query, value.orElse("<degraded>"));
                return value;
            };
            var retriever = new LegalKnowledgeRetriever(sources, chunks, noNetwork, p, json, new HybridLegalRanker(p),
                    rewriter, usesLlm ? stages.reranker() : LegalPassageReranker.NONE);
            double recall = 0, hit = 0, rr = 0, ndcg = 0;
            Map<String, List<Metrics>> byType = new TreeMap<>();
            for (Question q : questions) {
                var passages = retriever.retrieve(q.query(), q.region(), LocalDate.parse(q.asOf()), k);
                Metrics m = metrics(passages.stream().map(v -> v.chunkId()).toList(), q.relevance(), k);
                recall += m.recall(); hit += m.hitRate(); rr += m.mrr(); ndcg += m.ndcg();
                byType.computeIfAbsent(q.queryType() == null ? "unspecified" : q.queryType(), ignored -> new ArrayList<>()).add(m);
                details.add(Map.of("mode", mode, "question", q, "metrics", m, "ranking", passages));
            }
            int n = questions.size();
            csv.append(String.format(Locale.ROOT, "%s,%d,%d,%.8f,%.8f,%.8f,%.8f%n", mode, k, n, recall/n, hit/n, rr/n, ndcg/n));
            configurations.add(Map.of("mode", mode, "retrieval", p.getRetrieval(), "vectorEnabled", false,
                    "chatModel", usesLlm ? stages.properties().getChatModel() : "none"));
            byType.forEach((type, values) -> slices.append(String.format(Locale.ROOT,
                    "%s,%s,%d,%d,%.8f,%.8f,%.8f,%.8f%n", mode, type, k, values.size(),
                    values.stream().mapToDouble(Metrics::recall).average().orElseThrow(),
                    values.stream().mapToDouble(Metrics::hitRate).average().orElseThrow(),
                    values.stream().mapToDouble(Metrics::mrr).average().orElseThrow(),
                    values.stream().mapToDouble(Metrics::ndcg).average().orElseThrow())));
        }
        Path output = Path.of(System.getProperty("legal.eval.output", "target/legal-eval"));
        Files.createDirectories(output);
        Files.writeString(output.resolve("summary.csv"), csv);
        Files.writeString(output.resolve("slices.csv"), slices);
        json.writerWithDefaultPrettyPrinter().writeValue(output.resolve("details.json").toFile(), Map.of(
                "description", data.description(), "split", split, "k", k,
                "datasetSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "status", status, "unreviewedQuestions", unreviewed,
                "configurations", configurations, "rewrites", rewrites, "results", details));
        System.out.println("Offline retrieval evaluation (BM25 variant), status=" + status + ", split=" + split + "\n" + csv);
    }

    /**
     * Real model calls for the "+rewrite" / "+llmrerank" modes. The key is read from the environment only
     * (LEGAL_EVAL_API_KEY, then DEEPSEEK_API_KEY) and never written to the report.
     */
    record LlmStages(LegalAiProperties properties, LegalQueryRewriter rewriter, LegalPassageReranker reranker) {
        static LlmStages fromEnvironment(ObjectMapper json) {
            String key = Optional.ofNullable(System.getenv("LEGAL_EVAL_API_KEY")).orElse(System.getenv("DEEPSEEK_API_KEY"));
            if (key == null || key.isBlank()) throw new IllegalStateException("Set LEGAL_EVAL_API_KEY or DEEPSEEK_API_KEY for LLM modes");
            LegalAiProperties p = new LegalAiProperties();
            p.setApiKey(key);
            p.setBaseUrl(System.getProperty("legal.eval.baseUrl", "https://api.deepseek.com"));
            p.setChatModel(System.getProperty("legal.eval.chatModel", "deepseek-chat"));
            p.setReadTimeoutMillis(60000);
            p.setFailureThreshold(1000);
            p.getRetrieval().setQueryRewriteEnabled(true);
            p.getRetrieval().setLlmRerankEnabled(true);
            var guard = new com.boxim.legal.core.integration.ai.DashScopeCallGuard(p);
            var builder = org.springframework.web.client.RestClient.builder();
            return new LlmStages(p, new com.boxim.legal.core.integration.ai.LlmLegalQueryRewriter(p, json, builder, guard),
                    new com.boxim.legal.core.integration.ai.LlmLegalPassageReranker(p, json, builder, guard));
        }

        void enable(LegalAiProperties.Retrieval retrieval) {
            retrieval.setLlmRerankCandidates(Integer.getInteger("legal.eval.llmRerankCandidates", 20));
        }
    }

    /** "hybrid@intentWeight=2;rrfK=10" tunes one configuration without editing production defaults. */
    static void applyOverrides(LegalAiProperties p, String mode) {
        int at = mode.indexOf('@');
        if (at < 0) return;
        var r = p.getRetrieval();
        for (String pair : mode.substring(at + 1).split(";")) {
            String[] kv = pair.split("=", 2);
            double v = Double.parseDouble(kv[1]);
            switch (kv[0]) {
                case "lexicalWeight" -> r.setLexicalWeight(v);
                case "intentWeight" -> r.setIntentWeight(v);
                case "articleWeight" -> r.setArticleWeight(v);
                case "rerankWeight" -> r.setRerankWeight(v);
                case "rrfK" -> r.setRrfK((int) v);
                default -> throw new IllegalArgumentException("Unknown override: " + kv[0]);
            }
        }
    }

    static String reviewStatus(String split, long unreviewed, boolean allowUnreviewed) {
        if (unreviewed > 0 && !split.equals("smoke") && !allowUnreviewed)
            throw new IllegalArgumentException("Human review pending; use legal.eval.allowUnreviewed=true only for a DRAFT report");
        return split.equals("smoke") ? "SMOKE" : unreviewed > 0 ? "DRAFT_UNREVIEWED" : "REVIEWED";
    }

    @Test
    void draftCannotBeReportedAsReviewed() {
        assertThrows(IllegalArgumentException.class, () -> reviewStatus("test", 1, false));
        assertEquals("DRAFT_UNREVIEWED", reviewStatus("all", 128, true));
        assertEquals("REVIEWED", reviewStatus("test", 0, false));
    }

    static void validate(Dataset data) {
        Objects.requireNonNull(data.description(), "description");
        Map<Long, LegalSource> sources = data.sources().stream().collect(Collectors.toMap(LegalSource::getId, s -> s));
        Map<Long, LegalSourceChunk> chunks = data.chunks().stream().collect(Collectors.toMap(LegalSourceChunk::getId, c -> c));
        if (sources.isEmpty() || chunks.isEmpty()) throw new IllegalArgumentException("Empty corpus");
        for (LegalSource s : sources.values()) {
            if (s.getId() == null || s.getTitle() == null || s.getRegionCode() == null || s.getEffectiveFrom() == null
                    || s.getStatus() == null) throw new IllegalArgumentException("Incomplete source");
        }
        for (LegalSourceChunk c : chunks.values()) {
            if (c.getId() == null || !sources.containsKey(c.getSourceId()) || c.getChunkText() == null || c.getChunkText().isBlank())
                throw new IllegalArgumentException("Invalid chunk: " + c.getId());
        }
        Set<String> ids = new HashSet<>();
        Set<String> queries = new HashSet<>();
        Map<String, String> familySplits = new HashMap<>();
        for (Question q : data.questions()) {
            if (q.id() == null || !ids.add(q.id()) || q.query() == null || q.query().isBlank()
                    || q.split() == null || q.region() == null) throw new IllegalArgumentException("Invalid question: " + q.id());
            LocalDate date = LocalDate.parse(q.asOf());
            if (!queries.add(q.query().replaceAll("\\s+", ""))) throw new IllegalArgumentException("Duplicate question text: " + q.id());
            if (q.family() != null) {
                String previous = familySplits.putIfAbsent(q.family(), q.split());
                if (previous != null && !previous.equals(q.split())) throw new IllegalArgumentException("Family leaks across splits: " + q.family());
            }
            metrics(List.of(), q.relevance(), 4);
            for (Long id : q.relevance().keySet()) {
                if (!chunks.containsKey(id)) throw new IllegalArgumentException("Unknown gold chunk: " + id);
                LegalSource s = sources.get(chunks.get(id).getSourceId());
                if (s.getStatus() != 1 || !(s.getRegionCode().equalsIgnoreCase("GLOBAL") || s.getRegionCode().equalsIgnoreCase(q.region()))
                        || s.getEffectiveFrom().isAfter(date) || (s.getEffectiveTo() != null && s.getEffectiveTo().isBefore(date)))
                    throw new IllegalArgumentException("Gold source is ineligible: " + q.id());
                if (sources.values().stream().anyMatch(other -> other.getStatus() == 1
                        && other.getTitle().equals(s.getTitle()) && other.getRegionCode().equals(s.getRegionCode())
                        && other.getEffectiveFrom().isAfter(s.getEffectiveFrom()) && !other.getEffectiveFrom().isAfter(date)
                        && (other.getEffectiveTo() == null || !other.getEffectiveTo().isBefore(date))))
                    throw new IllegalArgumentException("Gold source has been superseded: " + q.id());
            }
        }
    }
}
