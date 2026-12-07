package com.boxim.legal.core.config;

import com.boxim.legal.core.integration.ai.DashScopeCallGuard;
import com.boxim.legal.core.integration.ai.DashScopeLegalEmbeddingClient;
import com.boxim.legal.core.integration.ai.LegalEmbeddingCache;
import com.boxim.legal.core.integration.ai.NoopLegalEmbeddingClient;
import com.boxim.legal.core.service.LegalEmbeddingClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class LegalEmbeddingConfig {

    @Bean
    @ConditionalOnProperty(prefix = "legal.ai.embedding", name = "enabled", havingValue = "true")
    @ConditionalOnMissingBean(LegalEmbeddingClient.class)
    public LegalEmbeddingClient dashScopeEmbeddingClient(LegalAiProperties properties, ObjectMapper objectMapper,
                                                         RestClient.Builder restClientBuilder,
                                                         LegalEmbeddingCache cache, DashScopeCallGuard callGuard) {
        return new DashScopeLegalEmbeddingClient(properties, objectMapper, restClientBuilder, cache, callGuard);
    }

    @Bean
    @ConditionalOnMissingBean(LegalEmbeddingClient.class)
    public LegalEmbeddingClient noopEmbeddingClient() {
        return new NoopLegalEmbeddingClient();
    }
}
