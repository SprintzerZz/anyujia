package com.bx.implatform.metrics;

import com.bx.implatform.config.props.RateLimitProperties;
import com.bx.implatform.controller.MessageSyncController;
import com.bx.implatform.dto.ClientReorderMetricsDTO;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.service.GroupMessageService;
import com.bx.implatform.service.PrivateMessageService;
import com.bx.implatform.session.UserSession;
import com.bx.implatform.util.RateLimiter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MessageObservabilityMetricsTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private PrivateMessageService privateMessageService;
    @Mock
    private GroupMessageService groupMessageService;

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void recordsClientReorderWaitHistogramOutOfOrderRateAndPrometheusScrape() {
        PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prometheus, 10_000L, 5, 10_000L);

        ClientReorderMetricsDTO dto = new ClientReorderMetricsDTO();
        dto.setPlatform("web");
        dto.setChatType("group");
        dto.setReceivedCount(1000);
        dto.setOutOfOrderCount(660);
        dto.setGapPullTriggered(12);
        dto.setGapPullCancelled(8);
        dto.setStormEvents(2);
        dto.setBufferOverflows(1);
        dto.setReorderWaitMsSamples(List.of(15L, 80L, 210L, 420L));

        metrics.recordClientMetrics(dto);

        assertEquals(1000.0, prometheus.counter("im.client.messages.received", "chat_type", "group", "platform", "web").count());
        assertEquals(660.0, prometheus.counter("im.client.messages.out_of_order", "chat_type", "group", "platform", "web").count());
        assertEquals(2.0, prometheus.counter("im.client.gap.pull.storm.events", "chat_type", "group", "platform", "web").count());

        Timer timer = prometheus.find("im.client.reorder.wait").tags("chat_type", "group", "platform", "web").timer();
        assertEquals(4L, timer.count());

        String scrape = prometheus.scrape();
        assertTrue(scrape.contains("im_client_messages_out_of_order_total"));
        assertTrue(scrape.contains("im_client_reorder_wait_seconds_bucket"));
        assertTrue(scrape.contains("im_client_gap_pull_storm_events_total"));
    }

    @Test
    void slidingWindowStormCooldownAndRateLimiterIntegration() {
        PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prometheus, 10_000L, 3, 5_000L);

        assertFalse(metrics.observeGroupSyncArrival(301L, 1_000L));
        assertFalse(metrics.observeGroupSyncArrival(301L, 2_000L));
        assertTrue(metrics.observeGroupSyncArrival(301L, 3_000L));
        assertFalse(metrics.observeGroupSyncArrival(301L, 4_000L)); // within 5s cooldown
        assertTrue(metrics.observeGroupSyncArrival(301L, 8_500L));  // > 5s cooldown and still >=3 in 10s window

        assertEquals(2.0, prometheus.counter("im.sync.storm.detected", "chat_type", "group", "trigger", "burst_window").count());

        // Wire into RateLimiter and verify rejection increments both rate-limit and storm counter
        RateLimitProperties props = new RateLimitProperties();
        props.setEnabled(true);
        RateLimiter limiter = new RateLimiter(redis, props, metrics);
        when(redis.execute(any(RedisScript.class), anyList(), any(), any(), any())).thenReturn(0L);

        assertThrows(GlobalException.class, () -> limiter.checkGroupSync(301L));
        assertEquals(1.0, prometheus.counter("im.rate.limit.rejected", "scene", "group_sync").count());
        assertEquals(1.0, prometheus.counter("im.sync.storm.detected", "chat_type", "group", "trigger", "rate_limit").count());

        // Verify Kafka node topic tag normalization avoids dynamic serverId cardinality explosion
        assertEquals("im.message.group.node", MessageObservabilityMetrics.normalizeTopicTag("im.message.group.12"));
        assertEquals("im.message.group.node.dlq", MessageObservabilityMetrics.normalizeTopicTag("im.message.group.12.dlq"));
        assertEquals("im.result.group.im-platform", MessageObservabilityMetrics.normalizeTopicTag("im.result.group.im-platform"));
    }

    @Test
    void controllerReportMetricsForwardsToObservabilityMetrics() {
        PrometheusMeterRegistry prometheus = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prometheus, 10_000L, 50, 10_000L);
        RateLimitProperties props = new RateLimitProperties();
        props.setEnabled(false);
        RateLimiter limiter = new RateLimiter(redis, props, metrics);

        UserSession session = new UserSession();
        session.setUserId(10L);
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("session", session);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));

        MessageSyncController controller = new MessageSyncController(privateMessageService, groupMessageService, limiter, metrics);
        ClientReorderMetricsDTO dto = new ClientReorderMetricsDTO();
        dto.setPlatform("uniapp");
        dto.setChatType("private");
        dto.setReceivedCount(50);
        dto.setOutOfOrderCount(5);
        dto.setReorderWaitMsSamples(List.of(32L, 64L));

        controller.reportMetrics(dto);

        assertEquals(50.0, prometheus.counter("im.client.messages.received", "chat_type", "private", "platform", "uniapp").count());
        assertEquals(5.0, prometheus.counter("im.client.messages.out_of_order", "chat_type", "private", "platform", "uniapp").count());
    }
}
