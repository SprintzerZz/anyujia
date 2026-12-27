package com.bx.imserver.metrics;

import com.bx.imserver.lifecycle.GracefulShutdown;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ServerPrometheusMetricsTest {

    @Test
    void scrapesOnlineChannelsDrainingAndKafkaParallelMetrics() {
        GracefulShutdown shutdown = mock(GracefulShutdown.class);
        when(shutdown.isDraining()).thenReturn(false);

        ServerPrometheusMetrics metrics = new ServerPrometheusMetrics(shutdown);
        metrics.init();
        metrics.registerConsumerConcurrency("im.message.group.1", 4);
        metrics.recordConsumeBatch("im.message.group.1", 64, 5_000_000L);
        metrics.recordDlqPublish("im.message.group.1.dlq");

        String scrape = metrics.scrape();
        assertTrue(scrape.contains("im_server_online_channels"));
        assertTrue(scrape.contains("im_server_draining"));
        assertTrue(scrape.contains("im_kafka_consumer_concurrency"));
        assertTrue(scrape.contains("im_kafka_consume_records_total"));
        assertTrue(scrape.contains("im_kafka_dlq_published_total"));
        assertTrue(scrape.contains("topic=\"im.message.group.node\""));
    }
}
