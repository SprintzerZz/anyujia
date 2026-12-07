package com.boxim.legal.core.config;

import com.boxim.legal.core.integration.ai.DashScopeCallGuard;
import com.boxim.legal.core.integration.ai.DashScopeLegalGroundingJudge;
import com.boxim.legal.core.integration.ai.NoopLegalGroundingJudge;
import com.boxim.legal.core.service.LegalGroundingJudge;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class LegalGroundingConfig {
    @Bean
    @ConditionalOnProperty(prefix = "legal.ai", name = "enabled", havingValue = "true")
    public LegalGroundingJudge dashScopeLegalGroundingJudge(LegalAiProperties properties, ObjectMapper objectMapper,
                                                            RestClient.Builder restClientBuilder,
                                                            DashScopeCallGuard callGuard) {
        return new DashScopeLegalGroundingJudge(properties, objectMapper, restClientBuilder, callGuard);
    }

    @Bean
    @ConditionalOnMissingBean(LegalGroundingJudge.class)
    public LegalGroundingJudge noopLegalGroundingJudge() {
        return new NoopLegalGroundingJudge();
    }
}
