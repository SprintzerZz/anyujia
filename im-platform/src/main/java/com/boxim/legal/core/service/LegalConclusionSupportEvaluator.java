package com.boxim.legal.core.service;

import com.boxim.legal.api.domain.vo.LegalCitationVO;
import com.boxim.legal.api.domain.vo.LegalConclusionSupportVO;
import com.boxim.legal.core.config.LegalAiProperties;
import com.boxim.legal.core.integration.ai.NoopLegalGroundingJudge;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Grounding gate over the allow-listed citations only; it never invents a citation.
 * Uses one batched LLM judgement per answer and falls back to a lexical baseline.
 */
@Service
public class LegalConclusionSupportEvaluator {
    private static final Pattern SEPARATOR = Pattern.compile("[。！？!?；;\\n]+|(?=\\d+[.)、])");
    private static final int MIN_CONCLUSION_LENGTH = 8;
    static final String METHOD_LLM = "LLM_JUDGE";
    static final String METHOD_LEXICAL = "LEXICAL_BASELINE";
    static final String METHOD_CONTRADICTION = "CONTRADICTION_BLOCKED";
    private final LegalGroundingJudge judge;
    private final LegalAiProperties properties;

    @Autowired
    public LegalConclusionSupportEvaluator(LegalGroundingJudge judge, LegalAiProperties properties) {
        this.judge = judge;
        this.properties = properties;
    }

    public LegalConclusionSupportEvaluator() {
        this(new NoopLegalGroundingJudge(), new LegalAiProperties());
    }

    public List<LegalConclusionSupportVO> evaluate(String answer, List<LegalCitationVO> citations) {
        if (answer == null || answer.isBlank()) {
            return List.of();
        }
        List<String> conclusions = SEPARATOR.splitAsStream(answer)
                .map(String::trim)
                .filter(value -> value.length() >= MIN_CONCLUSION_LENGTH)
                .filter(value -> !value.startsWith("基于") && !value.startsWith("说明"))
                .toList();
        if (conclusions.isEmpty()) {
            return List.of();
        }
        List<String> quotes = citations == null ? List.of()
                : citations.stream().map(citation -> citation.getQuote() == null ? "" : citation.getQuote()).toList();
        if (!quotes.isEmpty() && judge.isAvailable()) {
            Optional<List<LegalGroundingJudge.Verdict>> verdicts = judge.judge(conclusions, quotes);
            if (verdicts.isPresent() && verdicts.get().size() == conclusions.size()) {
                List<LegalConclusionSupportVO> result = new ArrayList<>(conclusions.size());
                for (int i = 0; i < conclusions.size(); i++) {
                    result.add(fromVerdict(conclusions.get(i), verdicts.get().get(i)));
                }
                return result;
            }
        }
        return conclusions.stream().map(conclusion -> lexical(conclusion, quotes)).toList();
    }

    public BigDecimal minimumScore(List<LegalConclusionSupportVO> supports) {
        return supports == null || supports.isEmpty() ? BigDecimal.ZERO
                : supports.stream().map(LegalConclusionSupportVO::getSupportScore)
                .min(Comparator.naturalOrder()).orElse(BigDecimal.ZERO);
    }

    private LegalConclusionSupportVO fromVerdict(String conclusion, LegalGroundingJudge.Verdict verdict) {
        double score = switch (verdict.label()) {
            case SUPPORTED -> 1D;
            case PARTIAL -> 0.6D;
            case UNSUPPORTED, CONTRADICTED -> 0D;
        };
        String level = switch (verdict.label()) {
            case SUPPORTED -> "SUPPORTED";
            case PARTIAL -> "PARTIAL";
            case UNSUPPORTED, CONTRADICTED -> "UNSUPPORTED";
        };
        boolean contradicted = verdict.label() == LegalGroundingJudge.Label.CONTRADICTED;
        String reason = verdict.reason() == null || verdict.reason().isBlank()
                ? defaultReason(verdict.label()) : verdict.reason();
        return support(conclusion, score, level,
                verdict.citationIndexes().stream().limit(3).toList(),
                contradicted ? METHOD_CONTRADICTION : METHOD_LLM, reason);
    }

    private String defaultReason(LegalGroundingJudge.Label label) {
        return switch (label) {
            case SUPPORTED -> "模型判定法规证据支持该结论";
            case PARTIAL -> "模型判定证据不足以完全支持该结论";
            case UNSUPPORTED -> "模型判定引用的法规证据未涉及该结论";
            case CONTRADICTED -> "模型判定结论与引用的法规证据冲突，已阻断正向支持";
        };
    }

    private LegalConclusionSupportVO lexical(String conclusion, List<String> quotes) {
        List<double[]> matches = new ArrayList<>();
        for (int i = 0; i < quotes.size(); i++) {
            double score = overlap(conclusion, quotes.get(i));
            if (score > 0D) {
                matches.add(new double[]{i + 1, score});
            }
        }
        matches.sort(Comparator.comparingDouble((double[] match) -> match[1]).reversed());
        double score = matches.isEmpty() ? 0D : Math.min(1D, matches.get(0)[1]);
        LegalAiProperties.Grounding config = properties.getGrounding();
        String level = score >= config.getSupportedThreshold() ? "SUPPORTED"
                : score >= config.getPartialThreshold() ? "PARTIAL" : "UNSUPPORTED";
        return support(conclusion, score, level,
                matches.stream().limit(3).map(match -> (int) match[0]).toList(), METHOD_LEXICAL,
                matches.isEmpty() ? "未找到可核验的法规证据引用" : "核验模型不可用，仅检测到法规文本词面重合");
    }

    private LegalConclusionSupportVO support(String conclusion, double score, String level,
                                             List<Integer> citationIndexes, String method, String reason) {
        LegalConclusionSupportVO support = new LegalConclusionSupportVO();
        support.setConclusion(conclusion);
        support.setSupportScore(BigDecimal.valueOf(score).setScale(4, RoundingMode.HALF_UP));
        support.setSupportLevel(level);
        support.setCitationIndexes(citationIndexes);
        support.setSupportMethod(method);
        support.setReason(reason);
        return support;
    }

    private double overlap(String left, String right) {
        if (right == null || right.isBlank()) {
            return 0D;
        }
        Set<String> leftTokens = tokens(left);
        Set<String> rightTokens = tokens(right);
        if (leftTokens.isEmpty()) {
            return 0D;
        }
        long hit = leftTokens.stream().filter(rightTokens::contains).count();
        return (double) hit / leftTokens.size();
    }

    private Set<String> tokens(String value) {
        Set<String> result = new HashSet<>();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isLetterOrDigit(c) || (c >= 0x4E00 && c <= 0x9FFF)) {
                result.add(String.valueOf(c));
            }
        }
        return result;
    }
}
