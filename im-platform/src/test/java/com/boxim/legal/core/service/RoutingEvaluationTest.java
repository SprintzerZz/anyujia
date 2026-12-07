package com.boxim.legal.core.service;

import static org.junit.jupiter.api.Assertions.*;

import com.boxim.legal.core.service.LegalQueryRouter.RouteType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

class RoutingEvaluationTest {
    record Question(String id, String query, RouteType expectedRoute, Boolean standaloneAllowed,
                    String family, String split, boolean reviewed, String rationale) {}
    record Dataset(String description, List<Question> questions) {}
    record Prediction(Question question, RouteType predicted, boolean standalonePredicted, String reason) {}

    static Map<String, Object> summarize(List<Prediction> predictions) {
        if (predictions.isEmpty()) throw new IllegalArgumentException("No routing questions selected");
        Map<RouteType, Map<RouteType, Integer>> confusion = new LinkedHashMap<>();
        for (RouteType expected : RouteType.values()) {
            Map<RouteType, Integer> row = new LinkedHashMap<>();
            for (RouteType actual : RouteType.values()) row.put(actual, 0);
            confusion.put(expected, row);
        }
        int correct = 0, out = 0, rejectedOut = 0, in = 0, rejectedIn = 0;
        int standaloneCount = 0, standaloneCorrect = 0;
        for (Prediction p : predictions) {
            confusion.get(p.question().expectedRoute()).merge(p.predicted(), 1, Integer::sum);
            if (p.predicted() == p.question().expectedRoute()) correct++;
            if (p.question().expectedRoute() == RouteType.OUT_OF_SCOPE) {
                out++;
                if (p.predicted() == RouteType.OUT_OF_SCOPE) rejectedOut++;
            } else {
                in++;
                if (p.predicted() == RouteType.OUT_OF_SCOPE) rejectedIn++;
            }
            if (p.question().standaloneAllowed() != null) {
                standaloneCount++;
                if (p.question().standaloneAllowed() == p.standalonePredicted()) standaloneCorrect++;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("questions", predictions.size());
        result.put("accuracy", (double) correct / predictions.size());
        result.put("outOfScopeQuestions", out);
        result.put("outOfScopeRejected", rejectedOut);
        result.put("outOfScopeRejectionRate", out == 0 ? null : (double) rejectedOut / out);
        result.put("inScopeQuestions", in);
        result.put("inScopeFalseRejections", rejectedIn);
        result.put("inScopeFalseRejectionRate", in == 0 ? null : (double) rejectedIn / in);
        result.put("standaloneLabeledQuestions", standaloneCount);
        result.put("standaloneAccuracy", standaloneCount == 0 ? null : (double) standaloneCorrect / standaloneCount);
        result.put("confusionMatrix", confusion);
        return result;
    }

    @Test
    void rejectionDenominatorAndMissingClasses() {
        Question out = new Question("o", "天气", RouteType.OUT_OF_SCOPE, false, "weather", "test", true, "nonlegal");
        Question in = new Question("i", "押金", RouteType.GENERAL, true, "deposit", "test", true, "rental");
        var stats = summarize(List.of(new Prediction(out, RouteType.GENERAL, false, ""),
                new Prediction(out, RouteType.OUT_OF_SCOPE, false, ""),
                new Prediction(in, RouteType.OUT_OF_SCOPE, false, "")));
        assertEquals(1D / 3, stats.get("accuracy"));
        assertEquals(0.5D, stats.get("outOfScopeRejectionRate"));
        assertEquals(1D, stats.get("inScopeFalseRejectionRate"));
        assertEquals(2D / 3, stats.get("standaloneAccuracy"));
        assertNull(summarize(List.of(new Prediction(in, RouteType.GENERAL, true, ""))).get("outOfScopeRejectionRate"));
        assertThrows(IllegalArgumentException.class, () -> summarize(List.of()));
    }

    @Test
    void evaluateRouting() throws Exception {
        String file = System.getProperty("legal.eval.routingDataset");
        Assumptions.assumeTrue(file != null, "Specify legal.eval.routingDataset or use deploy/legal-eval/run.ps1");
        ObjectMapper json = new ObjectMapper();
        byte[] bytes = Files.readAllBytes(Path.of(file));
        Dataset data = json.readValue(bytes, Dataset.class);
        Set<String> ids = new HashSet<>(), texts = new HashSet<>();
        Map<String, String> families = new HashMap<>();
        for (Question q : data.questions()) {
            if (q.id() == null || !ids.add(q.id()) || q.query() == null || q.query().isBlank()
                    || !texts.add(q.query().replaceAll("\\s+", "")) || q.expectedRoute() == null
                    || q.family() == null || q.split() == null || q.rationale() == null)
                throw new IllegalArgumentException("Invalid routing label: " + q.id());
            String previous = families.putIfAbsent(q.family(), q.split());
            if (previous != null && !previous.equals(q.split())) throw new IllegalArgumentException("Routing family leaks across splits");
        }
        String split = System.getProperty("legal.eval.split", "test");
        List<Question> selected = data.questions().stream().filter(q -> split.equals("all") || split.equals(q.split())).toList();
        long unreviewed = selected.stream().filter(q -> !q.reviewed()).count();
        String status = RetrievalEvaluationTest.reviewStatus(split, unreviewed, Boolean.getBoolean("legal.eval.allowUnreviewed"));
        LegalQueryRouter router = new LegalQueryRouter();
        List<Prediction> predictions = selected.stream().map(q -> {
            var route = router.route(q.query());
            // Mirrors LegalAnswerService: a named article is answered before the keyword scope check.
            // Every article in this dataset exists in the corpus, so a parsed reference stands in for a lookup hit.
            boolean standalone = !LegalArticleReference.extract(q.query()).isEmpty() || router.isRentalQuestion(q.query());
            return new Prediction(q, route.type(), standalone, route.reason());
        }).toList();
        Map<String, Object> summary = summarize(predictions);
        Path output = Path.of(System.getProperty("legal.eval.output", "target/legal-eval"));
        Files.createDirectories(output);
        json.writerWithDefaultPrettyPrinter().writeValue(output.resolve("routing.json").toFile(), Map.of(
                "description", data.description(), "status", status, "split", split, "unreviewedQuestions", unreviewed,
                "datasetSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                "summary", summary, "results", predictions));
        System.out.println("Routing evaluation " + status + ": " + summary);
    }
}
