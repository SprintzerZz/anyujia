package com.boxim.legal.core.integration.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class LlmRetrievalStageParserTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void rewriteKeepsTrimmedBoundedText() throws Exception {
        assertThat(LlmLegalQueryRewriter.parse(json, "{\"query\":\" 出租人交付租赁物 \"}")).contains("出租人交付租赁物");
        assertThat(LlmLegalQueryRewriter.parse(json, "{\"query\":\"\"}")).isEmpty();
        assertThat(LlmLegalQueryRewriter.parse(json, "{\"query\":\"" + "租".repeat(500) + "\"}").orElseThrow())
                .hasSize(LlmLegalQueryRewriter.MAX_REWRITE_LENGTH);
    }

    @Test
    void rankingDropsUnknownAndRepeatedNumbers() throws Exception {
        assertThat(LlmLegalPassageReranker.parse(json, "{\"ranking\":[2,2,9,1]}", 3)).containsExactly(1, 0);
        assertThatThrownBy(() -> LlmLegalPassageReranker.parse(json, "{\"ranking\":[9]}", 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmLegalPassageReranker.parse(json, "{}", 3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
