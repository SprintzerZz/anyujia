package com.boxim.legal.core.integration.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.boxim.legal.core.service.LegalGroundingJudge.Label;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class DashScopeLegalGroundingJudgeTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void alignsVerdictsToConclusionsAndDropsInvalidCitations() throws Exception {
        String content = """
                {"verdicts":[
                  {"conclusion":2,"label":"partial","citationIndexes":[2,9],"reason":"只覆盖前半句"},
                  {"conclusion":1,"label":"SUPPORTED","citationIndexes":[1],"reason":"直接对应"},
                  {"conclusion":3,"label":"SUPPORTED","citationIndexes":[7],"reason":"编造的编号"},
                  {"conclusion":5,"label":"SUPPORTED","citationIndexes":[1]}
                ]}""";

        var verdicts = DashScopeLegalGroundingJudge.parse(objectMapper, content, 4, 2);

        assertThat(verdicts).hasSize(4);
        assertThat(verdicts.get(0).label()).isEqualTo(Label.SUPPORTED);
        assertThat(verdicts.get(1).label()).isEqualTo(Label.PARTIAL);
        assertThat(verdicts.get(1).citationIndexes()).containsExactly(2);
        assertThat(verdicts.get(2).label()).isEqualTo(Label.UNSUPPORTED);
        assertThat(verdicts.get(3).label()).isEqualTo(Label.UNSUPPORTED);
    }

    @Test
    void rejectsResponsesWithoutUsableVerdicts() {
        assertThatThrownBy(() -> DashScopeLegalGroundingJudge.parse(objectMapper, "{\"answer\":\"x\"}", 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DashScopeLegalGroundingJudge.parse(objectMapper,
                "{\"verdicts\":[{\"conclusion\":9,\"label\":\"SUPPORTED\"}]}", 1, 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
