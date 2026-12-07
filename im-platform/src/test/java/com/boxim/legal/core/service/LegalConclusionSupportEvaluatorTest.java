package com.boxim.legal.core.service;

import com.boxim.legal.api.domain.vo.LegalCitationVO;
import com.boxim.legal.core.config.LegalAiProperties;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegalConclusionSupportEvaluatorTest {
    private static final LegalCitationVO CITATION = LegalCitationVO.builder()
            .index(1).title("民法典").quote("押金应当按照约定返还，不得无依据扣除").build();
    private static final String ANSWER = "押金应当按照约定返还，不得无依据扣除。房东可以任意收取三倍家具折旧费。";

    @Test
    void evaluatesEachConclusionAgainstOnlyAllowListedCitations() {
        var result = new LegalConclusionSupportEvaluator().evaluate(ANSWER, List.of(CITATION));

        assertThat(result).hasSize(2);
        assertThat(result.get(0).getSupportLevel()).isEqualTo("SUPPORTED");
        assertThat(result.get(0).getCitationIndexes()).containsExactly(1);
        assertThat(result.get(0).getSupportMethod()).isEqualTo("LEXICAL_BASELINE");
        assertThat(result.get(1).getSupportLevel()).isEqualTo("UNSUPPORTED");
        assertThat(result.get(1).getCitationIndexes()).isEmpty();
    }

    @Test
    void judgesAllConclusionsInOneBatchAndBlocksContradictions() {
        AtomicInteger calls = new AtomicInteger();
        LegalGroundingJudge judge = new FixedJudge(calls, Optional.of(List.of(
                new LegalGroundingJudge.Verdict(LegalGroundingJudge.Label.SUPPORTED, List.of(1), "直接对应"),
                new LegalGroundingJudge.Verdict(LegalGroundingJudge.Label.CONTRADICTED, List.of(1), "与第1条冲突"))));
        var evaluator = new LegalConclusionSupportEvaluator(judge, new LegalAiProperties());

        var result = evaluator.evaluate(ANSWER, List.of(CITATION));

        assertThat(calls).hasValue(1);
        assertThat(result.get(0).getSupportLevel()).isEqualTo("SUPPORTED");
        assertThat(result.get(0).getSupportMethod()).isEqualTo("LLM_JUDGE");
        assertThat(result.get(1).getSupportLevel()).isEqualTo("UNSUPPORTED");
        assertThat(result.get(1).getSupportMethod()).isEqualTo("CONTRADICTION_BLOCKED");
        assertThat(evaluator.minimumScore(result).doubleValue()).isZero();
    }

    @Test
    void fallsBackToLexicalBaselineWhenJudgeFails() {
        AtomicInteger calls = new AtomicInteger();
        var evaluator = new LegalConclusionSupportEvaluator(new FixedJudge(calls, Optional.empty()),
                new LegalAiProperties());

        var result = evaluator.evaluate(ANSWER, List.of(CITATION));

        assertThat(calls).hasValue(1);
        assertThat(result).extracting(support -> support.getSupportMethod())
                .containsOnly("LEXICAL_BASELINE");
        assertThat(result.get(0).getSupportLevel()).isEqualTo("SUPPORTED");
    }

    @Test
    void skipsJudgeWhenThereIsNoCitation() {
        AtomicInteger calls = new AtomicInteger();
        var evaluator = new LegalConclusionSupportEvaluator(new FixedJudge(calls, Optional.empty()),
                new LegalAiProperties());

        var result = evaluator.evaluate(ANSWER, List.of());

        assertThat(calls).hasValue(0);
        assertThat(result).extracting(support -> support.getSupportLevel()).containsOnly("UNSUPPORTED");
    }

    private record FixedJudge(AtomicInteger calls, Optional<List<Verdict>> verdicts) implements LegalGroundingJudge {
        @Override
        public Optional<List<Verdict>> judge(List<String> conclusions, List<String> evidences) {
            calls.incrementAndGet();
            return verdicts;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }
    }
}
