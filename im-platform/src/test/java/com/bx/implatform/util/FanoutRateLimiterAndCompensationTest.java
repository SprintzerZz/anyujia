package com.bx.implatform.util;

import com.bx.imclient.IMClient;
import com.bx.imclient.listener.MessageListenerMulticaster;
import com.bx.imclient.sender.GroupDispatchReport;
import com.bx.imclient.sender.IMSender;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.implatform.config.props.FanoutRateLimitProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.exception.GlobalException;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.service.impl.GroupDeliveryCompensationService;
import com.bx.implatform.service.impl.GroupMessageBatchStore;
import com.bx.implatform.vo.GroupMessageVO;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P3-09（扇出成本动态限流）、P3-10（部分节点失败投递补偿）与 P3-11（全链路分阶段指标）单元测试。
 */
@ExtendWith(MockitoExtension.class)
class FanoutRateLimiterAndCompensationTest {

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;
    @Mock
    private GroupMessageBatchStore batchStore;
    @Mock
    private RedissonClient redisson;
    @Mock
    private RLock rLock;
    @Mock
    private IMClient imClient;

    @Test
    void p309FanoutLimiterComputesSizeWeightScalesByGatewayLoadAndRejectsBeforeSeqNo() {
        FanoutRateLimitProperties props = new FanoutRateLimitProperties();
        props.setEnabled(true);
        props.setGlobalTokensPerSec(400_000L);
        props.setGroupTokensPerSec(150_000L);
        props.setNodeTokensPerSec(200_000L);

        PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prom, 10_000L, 50, 10_000L);

        when(batchStore.getConsecutiveFlushFailures()).thenReturn(0);
        when(batchStore.getOldestPendingAgeMs()).thenReturn(100L);
        when(redis.opsForValue()).thenReturn(valueOps);
        // 网关节点 1 处于 OVERLOAD (budgetFactor=0.35)
        when(valueOps.get(RedisKey.IM_SERVER_LOAD_PREFIX + ":1")).thenReturn("OVERLOAD|0.35|0.850|250|1700000000000");

        FanoutRateLimiter limiter = new FanoutRateLimiter(redis, props, batchStore, metrics);
        // 1. 大小权重计算：<=512B 权重 1.0；>512B 线性增加并封顶 4.0
        assertEquals(1.0, limiter.computeSizeWeight(128));
        assertEquals(2.0, limiter.computeSizeWeight(512 + 1024));
        assertEquals(4.0, limiter.computeSizeWeight(10_000));
        assertEquals(999L, limiter.computeCost(999, 128));
        assertEquals(1998L, limiter.computeCost(999, 512 + 1024));

        // 2. Lua 返回第 2 个桶（单群桶）不足，拒绝并建议 250ms 后重试
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenReturn(List.of(0L, 250L, 2L));

        GlobalException ex = assertThrows(GlobalException.class,
                () -> limiter.checkGroupFanout(301L, 999, 128, Map.of(1, 999)));
        assertTrue(ex.getMessage().contains("250ms"));

        String scrape = prom.scrape();
        assertTrue(scrape.contains("im_rate_limit_fanout_rejected_total{dimension=\"group\"} 1.0"));
        assertTrue(scrape.contains("im_rate_limit_rejected_total{scene=\"group_fanout_group\"} 1.0"));
    }

    @Test
    void p309StoragePressureRejectsNewSendsWhenFlushFailingOrStagingLagTooHigh() {
        FanoutRateLimitProperties props = new FanoutRateLimitProperties();
        props.setEnabled(true);
        props.setStorageMaxConsecutiveFlushFailures(3);
        props.setStorageOldestPendingStopMs(10_000L);

        PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prom, 10_000L, 50, 10_000L);
        FanoutRateLimiter limiter = new FanoutRateLimiter(redis, props, batchStore, metrics);

        // 刷库连续失败 >= 3
        when(batchStore.getConsecutiveFlushFailures()).thenReturn(3);
        var r1 = limiter.tryAcquireGroupFanout(301L, 100, 64, Map.of());
        assertFalse(r1.allowed());
        assertEquals("storage_flush_fail", r1.deniedDimension());

        // 最老未落库年龄 >= 10s
        when(batchStore.getConsecutiveFlushFailures()).thenReturn(0);
        when(batchStore.getOldestPendingAgeMs()).thenReturn(12_000L);
        var r2 = limiter.tryAcquireGroupFanout(301L, 100, 64, Map.of());
        assertFalse(r2.allowed());
        assertEquals("storage_lag", r2.deniedDimension());
    }

    @Test
    @SuppressWarnings("unchecked")
    void p310SenderIsolatesSingleNodeFailureWithoutAbortingHealthyNodes() {
        RedisMQTemplate redisMQ = mock(RedisMQTemplate.class);
        ValueOperations<String, Object> mqValOps = mock(ValueOperations.class);
        when(redisMQ.opsForValue()).thenReturn(mqValOps);
        MQPublisher publisher = mock(MQPublisher.class);
        MessageListenerMulticaster multicaster = mock(MessageListenerMulticaster.class);

        IMSender sender = new IMSender(publisher, multicaster);
        ReflectionTestUtils.setField(sender, "redisMQTemplate", redisMQ);
        ReflectionTestUtils.setField(sender, "appName", "im-platform");

        IMGroupMessage<String> msg = new IMGroupMessage<>();
        msg.setSender(new IMUserInfo(1L, 0));
        msg.setRecvIds(List.of(10L, 20L, 30L));
        msg.setRecvTerminals(List.of(0));
        msg.setSendToSelf(false);
        msg.setSendResult(false);
        msg.setRouteKey("g:301");
        msg.setData("hello");

        // 用户 10 在节点 1，用户 20 在节点 2，用户 30 离线
        when(mqValOps.multiGet(any())).thenReturn(java.util.Arrays.asList(1, 2, null));
        // 节点 2 发送失败，节点 1 成功
        doNothing().when(publisher).send(eq("im:message:group:1"), eq("g:301"), any());
        doThrow(new IllegalStateException("kafka timeout")).when(publisher).send(eq("im:message:group:2"), eq("g:301"), any());

        GroupDispatchReport report = sender.sendGroupMessageWithReport(msg);

        assertEquals(List.of(1), report.getSucceededServers());
        assertTrue(report.hasFailures());
        assertFalse(report.allFailed());
        assertEquals(1, report.getFailedServerReceivers().get(2).size());
        assertEquals(20L, report.getFailedServerReceivers().get(2).get(0).getId());
        assertEquals(2, report.getTotalOnlineTargets());
        assertEquals(1, report.getOfflineTargetCount());
    }

    @Test
    void p310CompensationRetriesFailedServerWithExponentialBackoffAndRecoversIdempotency() {
        PrometheusMeterRegistry prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(prom, 10_000L, 50, 10_000L);

        when(redis.opsForHash()).thenReturn(hashOps);
        when(redis.opsForZSet()).thenReturn(zSetOps);
        when(redisson.getLock(RedisKey.IM_LOCK_GROUP_DELIVERY_RETRY)).thenReturn(rLock);
        when(rLock.tryLock()).thenReturn(true);

        GroupDeliveryCompensationService service = new GroupDeliveryCompensationService(
                redis, redisson, imClient, batchStore, metrics, 3);

        GroupMessageVO vo = new GroupMessageVO();
        vo.setId(9001L);
        vo.setSeqNo(88L);
        vo.setGroupId(301L);
        vo.setContent("hi");

        GroupDispatchReport report = new GroupDispatchReport();
        report.recordServerFailure(2, List.of(new IMUserInfo(20L, 0)));

        String idempKey = GroupMessageBatchStore.buildIdempotencyKey(301L, 1L, "loc-9001");
        int enqueued = service.enqueueFailedServers(vo, new IMUserInfo(1L, 0), "g:301", true, idempKey, report);
        assertEquals(1, enqueued);

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(hashOps).put(eq(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH), eq("9001:2"), jsonCaptor.capture());
        String storedJson = jsonCaptor.getValue();

        // 1. 第一次补偿失败 -> 指数退避重试
        when(zSetOps.rangeByScore(eq(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET), eq(0.0), anyDouble(), eq(0L), eq(50L)))
                .thenReturn(Set.of("9001:2"));
        when(hashOps.get(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, "9001:2")).thenReturn(storedJson);
        doThrow(new IllegalStateException("broker still down")).when(imClient)
                .pushGroupMessageToServer(eq(2), any(), anyList(), eq(true), any(), eq("g:301"));

        assertEquals(1, service.processDueRetries(10_000L));
        verify(hashOps, times(2)).put(eq(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH), eq("9001:2"), jsonCaptor.capture());
        String retriedJson = jsonCaptor.getValue();

        // 2. 第二次补偿成功 -> 清理补偿记录并标记幂等已发布
        when(hashOps.get(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, "9001:2")).thenReturn(retriedJson);
        doNothing().when(imClient).pushGroupMessageToServer(eq(2), any(), anyList(), eq(true), any(), eq("g:301"));

        assertEquals(1, service.processDueRetries(20_000L));
        verify(hashOps).delete(RedisKey.IM_GROUP_DELIVERY_RETRY_HASH, "9001:2");
        verify(zSetOps).remove(RedisKey.IM_GROUP_DELIVERY_RETRY_ZSET, "9001:2");
        verify(batchStore).markIdempotentPublished(idempKey);

        // P3-11 指标验证
        metrics.recordGroupSendStage("redis_enqueue", 1_500_000L);
        metrics.recordGroupSendStage("kafka_publish", 4_200_000L);
        String scrape = prom.scrape();
        assertTrue(scrape.contains("im_delivery_compensation_total{outcome=\"enqueued\"} 1.0"));
        assertTrue(scrape.contains("im_delivery_compensation_total{outcome=\"retry_failed\"} 1.0"));
        assertTrue(scrape.contains("im_delivery_compensation_total{outcome=\"recovered\"} 1.0"));
        assertTrue(scrape.contains("im_group_send_stage_duration_seconds_bucket"));
    }
}
