package com.boxim.legal.integration;

import com.boxim.legal.core.service.LegalAgentService;
import com.boxim.legal.core.service.LegalAgentEventSubscriptionService;
import com.bx.implatform.config.LegalIntegrationConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Exercises real Spring construction without connecting to external services or running schedulers. */
class BoxLegalWiringTest {
    @Test
    void disabledIntegrationDoesNotRegisterLegalServices() {
        new ApplicationContextRunner().withUserConfiguration(LegalIntegrationConfig.class)
                .withPropertyValues("legal.enabled=false").run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(LegalAgentService.class);
                });
    }

    @Test
    void enabledIntegrationWiresAgainstBoxInfrastructure() throws Exception {
        var runner = new ApplicationContextRunner().withUserConfiguration(LegalIntegrationConfig.class)
                .withPropertyValues("legal.enabled=true")
                .withBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules())
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(RestClient.Builder.class, RestClient::builder);
        String[] infrastructure = {
                "com.bx.implatform.util.RentRoleChecker", "com.bx.implatform.mapper.ContractMapper",
                "com.bx.implatform.mapper.PrivateMessageMapper", "com.bx.implatform.mapper.HouseMapper",
                "com.bx.implatform.service.impl.PrivateMessageBatchStore", "com.bx.implatform.thirdparty.storage.FileStorageAPI",
                "com.bx.imcommon.mq.MQPublisher", "org.springframework.jdbc.core.JdbcTemplate",
                "org.springframework.data.redis.core.StringRedisTemplate",
                "org.springframework.data.redis.connection.RedisConnectionFactory", "org.redisson.api.RedissonClient",
                "com.boxim.legal.core.service.LegalAgentEventSubscriptionService",
                "com.bx.implatform.mapper.UserMapper", "com.bx.implatform.mapper.FileInfoMapper",
                "com.bx.implatform.config.props.StorageProperties"
        };
        for (String type : infrastructure) runner = mockBean(runner, Class.forName(type));
        String[] mappers = {"LegalAgentConversationMapper", "LegalAgentMemorySnapshotMapper", "LegalAgentReviewMapper",
                "LegalAgentStageCheckpointMapper", "LegalAgentTaskEventMapper", "LegalAgentTaskMapper", "LegalAgentTaskOutboxMapper",
                "LegalAssessmentContextSnapshotMapper", "LegalAssessmentJobMapper", "LegalChatSessionMapper", "LegalContractMapper", "LegalDocumentBlockMapper",
                "LegalEvidenceRefMapper", "LegalRiskItemMapper", "LegalSourceChunkMapper", "LegalSourceMapper", "LegalTraceEventMapper"};
        for (String mapper : mappers) runner = mockBean(runner, Class.forName("com.boxim.legal.core.mapper." + mapper));
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(LegalAgentService.class);
            assertThat(context).hasSingleBean(com.boxim.legal.core.mq.LegalAgentTaskConsumer.class);
            try {
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                        .standaloneSetup(context.getBean(com.boxim.legal.core.controller.LegalController.class)).build();
                // Inherited API method annotations must also use attributes, not gateway headers.
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/legal/assessments/100")
                        .header("userId", "10").header("userType", "1").header("userFrom", "app"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
        });
    }

    private <T> ApplicationContextRunner mockBean(ApplicationContextRunner runner, Class<T> type) {
        String name = java.beans.Introspector.decapitalize(type.getSimpleName());
        return runner.withBean(name, type, () -> mock(type));
    }
}
