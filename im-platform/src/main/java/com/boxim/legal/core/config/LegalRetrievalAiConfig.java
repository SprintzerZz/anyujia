package com.boxim.legal.core.config;

import com.boxim.legal.core.integration.ai.DashScopeCallGuard;
import com.boxim.legal.core.integration.ai.LlmLegalPassageReranker;
import com.boxim.legal.core.integration.ai.LlmLegalQueryRewriter;
import com.boxim.legal.core.service.LegalPassageReranker;
import com.boxim.legal.core.service.LegalQueryRewriter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class LegalRetrievalAiConfig {
    @Bean
    @ConditionalOnProperty(prefix = "legal.ai", name = "enabled", havingValue = "true")
    public LegalQueryRewriter llmLegalQueryRewriter(LegalAiProperties properties, ObjectMapper objectMapper,
                                                    RestClient.Builder restClientBuilder,
                                                    DashScopeCallGuard callGuard) {
        return new LlmLegalQueryRewriter(properties, objectMapper, restClientBuilder, callGuard);
    }

    @Bean
    @ConditionalOnMissingBean(LegalQueryRewriter.class)
    public LegalQueryRewriter noopLegalQueryRewriter() {
        return LegalQueryRewriter.NONE;
    }

    @Bean
    @ConditionalOnProperty(prefix = "legal.ai", name = "enabled", havingValue = "true")
    public LegalPassageReranker llmLegalPassageReranker(LegalAiProperties properties, ObjectMapper objectMapper,
                                                        RestClient.Builder restClientBuilder,
                                                        DashScopeCallGuard callGuard) {
        return new LlmLegalPassageReranker(properties, objectMapper, restClientBuilder, callGuard);
    }

    @Bean
    @ConditionalOnMissingBean(LegalPassageReranker.class)
    public LegalPassageReranker noopLegalPassageReranker() {
        return LegalPassageReranker.NONE;
    }
}
