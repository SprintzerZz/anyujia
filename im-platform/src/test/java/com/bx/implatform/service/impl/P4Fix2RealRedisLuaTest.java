package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.imclient.IMClient;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.implatform.config.props.DeliveryAckProperties;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.mapper.PrivateMessageMapper;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import com.bx.implatform.vo.PrivateMessageVO;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 在隔离的本地 Redis 实例（随机端口、无持久化）上执行真实 Lua 脚本与业务方法的集成验证，
 * 覆盖 P1-R04、P1-R05、P1-R06、P1-R07、P2-R03、P2-R04 全部关键状态转换。
 */
class P4Fix2RealRedisLuaTest {

    private static Process redisProcess;
    private static Path tempDir;
    private static RedissonClient redissonClient;
    private static RedissonConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;

    @BeforeAll
    static void startIsolatedRedis() throws Exception {
        String redisBin = resolveRedisServerExecutable();
        Assumptions.assumeTrue(redisBin != null, "redis-server not found on PATH; skipping real Redis Lua tests");

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        tempDir = Files.createTempDirectory("box_im_p4fix2_redis_");
        ProcessBuilder pb = new ProcessBuilder(
                redisBin,
                "--bind", "127.0.0.1",
                "--port", Integer.toString(port),
                "--appendonly", "no",
                "--save", "",
                "--loglevel", "warning"
        );
        pb.directory(tempDir.toFile());
        pb.redirectErrorStream(true);
        redisProcess = pb.start();

        // Wait briefly for redis-server to bind port before creating RedissonClient
        Thread.sleep(300L);
        Config config = new Config();
        config.useSingleServer()
                .setAddress("redis://127.0.0.1:" + port)
                .setConnectionMinimumIdleSize(1)
                .setConnectionPoolSize(4)
                .setConnectTimeout(3000)
                .setTimeout(3000);
        redissonClient = Redisson.create(config);
        connectionFactory = new RedissonConnectionFactory(redissonClient);
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        redis.afterPropertiesSet();

        long deadline = System.currentTimeMillis() + 5000L;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline && redisProcess.isAlive()) {
            try {
                if ("PONG".equals(redis.getConnectionFactory().getConnection().ping())) {
                    ready = true;
                    break;
                }
            } catch (Exception ignored) {
                Thread.sleep(50);
            }
        }
        Assumptions.assumeTrue(ready, "Isolated redis-server did not become ready in time");
    }

    @AfterAll
    static void stopIsolatedRedis() {
        if (connectionFactory != null) {
            try {
                connectionFactory.destroy();
            } catch (Exception ignored) {
            }
        }
        if (redissonClient != null) {
            try {
                redissonClient.shutdown();
            } catch (Exception ignored) {
            }
        }
        if (redisProcess != null) {
            redisProcess.destroy();
            try {
                redisProcess.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (redisProcess.isAlive()) {
                redisProcess.destroyForcibly();
            }
        }
        if (tempDir != null) {
            try {
                Files.walk(tempDir)
                        .sorted((a, b) -> b.compareTo(a))
                        .map(Path::toFile)
                        .forEach(File::delete);
            } catch (Exception ignored) {
            }
        }
    }

    @BeforeEach
    void flushDb() {
        redis.getConnectionFactory().getConnection().serverCommands().flushDb();
    }

    @Test
    void p1r04_realLua_staleWorkerAt18000CannotRenewOrSendAfterLeaseExpiredAt16001() {
        IMClient imClient = mock(IMClient.class);
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(reg, 10_000L, 50, 10_000L);

        PrivateDeliveryCompensationService workerA =
                new PrivateDeliveryCompensationService(redis, imClient, metrics, 3, 15_000L, 10);
        AtomicLong clockA = new AtomicLong(1001L);
        workerA.setClock(clockA::get);

        // Seed two due tasks at t=1000
        seedDeliveryTask(101L, 1000L);
        seedDeliveryTask(102L, 1000L);

        // When task 101 dispatches, simulate slow work advancing clockA past lease expiry (16001 -> 18000)!
        when(imClient.sendPrivateMessageWithReport(any())).thenAnswer(inv -> {
            clockA.set(18_000L);
            return new PrivateDispatchReport();
        });

        workerA.processDueDeliveries();

        // Task 101 was verified at 1001 (sent once), then completeDelivery at 18000 MUST fail (lease_lost),
        // AND task 102 verified at 18000 MUST fail (lease_lost) and MUST NOT be sent!
        verify(imClient, times(1)).sendPrivateMessageWithReport(any());
        // Task 102 remains in ZSet with original expired score 16001 (NOT renewed to 33000!)
        Double score102 = redis.opsForZSet().score(RedisKey.IM_PRIVATE_DELIVERY_ZSET, "102");
        assertEquals(16001.0, score102);
        assertTrue(reg.find("im.private.delivery.compensation").tag("outcome", "lease_lost").counter().count() >= 2.0);
    }

    @Test
    void p1r05_realLua_backoffTaskAt6000CannotBeClaimedAt1001AndConcurrentClaimsAt6000AllowOnlyOne() throws Exception {
        IMClient imClient = mock(IMClient.class);
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        MessageObservabilityMetrics metrics = new MessageObservabilityMetrics(reg, 10_000L, 50, 10_000L);
        when(imClient.sendPrivateMessageWithReport(any())).thenReturn(new PrivateDispatchReport());

        PrivateDeliveryCompensationService comp =
                new PrivateDeliveryCompensationService(redis, imClient, metrics, 3, 15_000L, 10);

        // Task 201 rescheduled with backoff until 6000 (no active lease in LEASE hash!)
        seedDeliveryTask(201L, 6000L);
        assertNull(redis.opsForHash().get(RedisKey.IM_PRIVATE_DELIVERY_LEASE, "201"));

        // 1. At t=1001: MUST refuse (still in backoff!), MUST NOT send, MUST NOT alter ZSet score 6000
        PrivateDeliveryCompensationService.ClaimOutcome early = comp.tryClaimAndDispatchExpired(201L, 1001L);
        assertEquals(PrivateDeliveryCompensationService.ClaimOutcome.ACTIVE_LEASE, early);
        verify(imClient, never()).sendPrivateMessageWithReport(any());
        assertEquals(6000.0, redis.opsForZSet().score(RedisKey.IM_PRIVATE_DELIVERY_ZSET, "201"));

        // 2. Missing schedule record (payload exists without ZSet score): conservatively rejected
        seedDeliveryTask(202L, 6000L);
        redis.opsForZSet().remove(RedisKey.IM_PRIVATE_DELIVERY_ZSET, "202");
        PrivateDeliveryCompensationService.ClaimOutcome missingSched = comp.tryClaimAndDispatchExpired(202L, 6000L);
        assertEquals(PrivateDeliveryCompensationService.ClaimOutcome.ACTIVE_LEASE, missingSched);
        verify(imClient, never()).sendPrivateMessageWithReport(any());

        // 3. At t=6000: 4 concurrent callers -> EXACTLY ONE claims and dispatches!
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<PrivateDeliveryCompensationService.ClaimOutcome>> jobs = List.of(
                    () -> comp.tryClaimAndDispatchExpired(201L, 6000L),
                    () -> comp.tryClaimAndDispatchExpired(201L, 6000L),
                    () -> comp.tryClaimAndDispatchExpired(201L, 6000L),
                    () -> comp.tryClaimAndDispatchExpired(201L, 6000L)
            );
            List<Future<PrivateDeliveryCompensationService.ClaimOutcome>> futures = pool.invokeAll(jobs);
            long claimedCount = 0;
            for (Future<PrivateDeliveryCompensationService.ClaimOutcome> f : futures) {
                if (f.get() == PrivateDeliveryCompensationService.ClaimOutcome.CLAIMED) {
                    claimedCount++;
                }
            }
            assertEquals(1L, claimedCount, "Exactly ONE concurrent caller at t=6000 may claim & dispatch");
            verify(imClient, times(1)).sendPrivateMessageWithReport(any());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void p1r06_realLua_blocksStaleTrackDowngradeAndStaleOrConflictingChannelOrEmptyAck() {
        DeliveryAckTracker tracker = newAckTracker(mock(IMClient.class), mock(PrivateMessageBatchStore.class),
                mock(PrivateMessageMapper.class), mock(OfflinePushService.class));
        tracker.setClock(() -> 5000L);

        // 1. Register new connection 2000_2_new
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "2000_2_new")));
        String meta = (String) redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "7:2:1");
        assertEquals("0|5000|2000_2_new", meta);

        // 2. Stale send callback 1000_1_old arrives -> MUST NOT downgrade META!
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "1000_1_old")));
        assertEquals("0|5000|2000_2_new", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "7:2:1"));

        // 3. Stale ACK 1000_1_old -> rejected, task intact
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(7L), "1000_1_old")));
        assertNotNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));

        // 4. Same ts & seq but DIFFERENT channel 2000_2_other -> rejected, task intact
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(7L), "2000_2_other")));
        assertNotNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));

        // 5. Empty connGen ACK against non-empty META -> rejected, task intact
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(7L), "")));
        assertNotNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));

        // 6. Exact matching ACK 2000_2_new -> accepted and cleaned!
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(7L), "2000_2_new")));
        assertNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "7:2:1"));

        // 7. Re-tracking with the ALREADY-ACKed 2000_2_new is skipped (recent bucket),
        //    while a NEWER connection 3000_3_brandnew IS allowed to track!
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "2000_2_new")));
        assertNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));

        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "3000_3_brandnew")));
        assertEquals("0|5000|3000_3_brandnew", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "7:2:1"));
    }

    @Test
    void p1r07_realLua_staleWorkerCannotRetryOrOverwriteDeadlineAndStaleOfflineCannotDeleteNewConn() {
        IMClient imClientA = mock(IMClient.class);
        IMClient imClientB = mock(IMClient.class);
        PrivateMessageBatchStore batchStore = mock(PrivateMessageBatchStore.class);
        PrivateMessageMapper mapper = mock(PrivateMessageMapper.class);
        OfflinePushService offlinePush = mock(OfflinePushService.class);

        PrivateMessage msg7 = new PrivateMessage();
        msg7.setId(7L);
        msg7.setSendId(1L);
        msg7.setRecvId(2L);
        msg7.setConvKey("1_2");
        msg7.setStatus(MessageStatus.PENDING.code());
        msg7.setType(MessageType.TEXT.code());
        msg7.setSendTime(new Date());
        when(batchStore.findPendingBatch(any())).thenReturn(Map.of(7L, msg7));

        DeliveryAckTracker workerA = newAckTracker(imClientA, batchStore, mapper, offlinePush);
        DeliveryAckTracker workerB = newAckTracker(imClientB, batchStore, mapper, offlinePush);
        workerA.setClock(() -> 10_000L);

        // Register task due at 25_000 (10_000 + 15_000)
        workerA.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "5000_5_ch")));

        // Simulate Worker A claimed at 30_000 (lease until 45_000), stalled while Worker B reclaimed at 45_001!
        AtomicInteger fetchCalls = new AtomicInteger(0);
        when(batchStore.findPendingBatch(any())).thenAnswer(inv -> {
            if (fetchCalls.incrementAndGet() == 1) {
                // Inside Worker A's batch BEFORE Worker A calls RECORD_RETRY_DISPATCH:
                // Worker B runs at 45_001, reclaims lease, increments attempt to 1, sets deadline 60_001!
                workerB.setClock(() -> 45_001L);
                workerB.processDueTimeouts();
            }
            return Map.of(7L, msg7);
        });

        workerA.setClock(() -> 30_000L);
        workerA.processDueTimeouts();

        // Worker B succeeded (attempt=1, pushed once, deadline=60_001)
        verify(imClientB, times(1)).sendPrivateMessage(any());
        // Stale Worker A MUST NOT push, MUST NOT increment attempt to 2, MUST NOT overwrite deadline to 45_000!
        verify(imClientA, never()).sendPrivateMessage(any());
        assertEquals("1|10000|5000_5_ch", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "7:2:1"));
        assertEquals(60_001.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));

        // Now terminal reconnects on 6000_6_new; stale offline cleanup with empty or old connGen MUST NOT delete!
        redis.opsForValue().set(IMRedisKey.userConnGenKey(2L, 1), "6000_6_new");
        workerA.trackBatch(List.of(new DeliveryAckTracker.TrackItem(7L, 2L, 1, "6000_6_new")));
        assertFalse(workerA.onTerminalOffline(7L, 2L, 1, ""));
        assertFalse(workerA.onTerminalOffline(7L, 2L, 1, "5000_5_ch"));
        assertNotNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "7:2:1"));
    }

    @Test
    void p2r03_realLua_resumableMultiPageLegacyDirtyBackfillCoversAll450EntriesAcrossInstances() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ReadPositionStore instanceA = new ReadPositionStore(redis, jdbc);
        ReadPositionStore instanceB = new ReadPositionStore(redis, jdbc);

        // Pre-seed 450 legacy dirty entries in Hash (> 2 pages of 200)
        Set<String> expectedPairs = new HashSet<>();
        for (int i = 1; i <= 450; i++) {
            String pair = i + ":" + (i + 1000);
            expectedPairs.add(pair);
            redis.opsForHash().put(RedisKey.IM_PRIVATE_READED_DIRTY, pair, "0:10");
        }

        // Page 1 by instance A
        int scanned1 = instanceA.backfillLegacyPrivateDirtySetIfNeeded();
        assertTrue(scanned1 > 0);
        // Simulate handoff to instance B until cursor completes (cursor key deleted)
        int rounds = 1;
        while (redis.opsForValue().get(RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR) != null && rounds < 20) {
            instanceB.backfillLegacyPrivateDirtySetIfNeeded();
            rounds++;
        }

        Set<String> backfilled = redis.opsForSet().members(RedisKey.IM_PRIVATE_READED_DIRTY_SET);
        assertEquals(expectedPairs, backfilled, "All 450 legacy dirty pairs across pages MUST be backfilled");
        assertNull(redis.opsForValue().get(RedisKey.IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR),
                "Cursor MUST be cleared after completing full scan round");
    }

    @Test
    void pendingBackfillPreservesIntegrity() {
        // 2. Legacy Pending backfill: valid entry gets DIR & META; corrupted entry preserved for inspection
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, mock(JdbcTemplate.class), null, null);
        PrivateMessage legacyValid = new PrivateMessage();
        legacyValid.setId(501L);
        legacyValid.setSeqNo(11L);
        legacyValid.setSendId(10L);
        legacyValid.setRecvId(20L);
        legacyValid.setConvKey("10_20");
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "501", 501.0);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "501", JSON.toJSONString(legacyValid));
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "502", 502.0);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "502", "{corrupted");

        assertTrue(store.hasUnindexedLegacyPending());
        PrivateMessageBatchStore.LegacyPendingBackfillReport report = store.backfillLegacyPendingIndexes(100);
        assertEquals(2, report.scanned());
        assertEquals(1, report.backfilled());
        assertEquals(1, report.unrecoverable());
        assertEquals("10:20:10_20|11", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "501"));
        assertEquals(501.0, redis.opsForZSet().score(PrivateMessageBatchStore.pendingDirKey(10L, 20L), "501"));
        // Corrupted record 502 MUST still be preserved in PENDING for inspection!
        assertEquals("{corrupted", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "502"));
    }

    @Test
    void p4fix3_01_p101_realLua_clockAdvanceDuringFetchRejectsBoundaryAndExpiredLeaseWithoutTakeover() {
        IMClient imClient = mock(IMClient.class);
        PrivateMessageBatchStore batchStore = mock(PrivateMessageBatchStore.class);
        PrivateMessageMapper mapper = mock(PrivateMessageMapper.class);
        OfflinePushService offlinePush = mock(OfflinePushService.class);

        PrivateMessage msg = new PrivateMessage();
        msg.setId(701L);
        msg.setSendId(1L);
        msg.setRecvId(2L);
        msg.setConvKey("1_2");
        msg.setStatus(MessageStatus.PENDING.code());
        msg.setType(MessageType.TEXT.code());
        msg.setSendTime(new Date());

        DeliveryAckTracker worker = newAckTracker(imClient, batchStore, mapper, offlinePush);
        AtomicLong clock = new AtomicLong(1001L);
        worker.setClock(clock::get);

        // Case 1: Claim at 1001 (lease until 16001), advance to 18000 during DB/Pending fetch (NO Worker B takeover)
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "701:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1", 1000.0);
        org.mockito.Mockito.doAnswer(inv -> {
            clock.set(18_000L);
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());

        worker.scan();

        verify(imClient, never()).sendPrivateMessage(any());
        String metaAfter18000 = (String) redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "701:2:1");
        assertTrue(metaAfter18000 != null && metaAfter18000.startsWith("0|500|v3_1_1_ch1|"),
                "Expired worker at 18000 must not increment attempt or clear lease, got: " + metaAfter18000);
        assertEquals(16001.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1"));

        // Case 2: Boundary 16001 (curUntil <= now -> rejected!)
        flushDb();
        org.mockito.Mockito.doAnswer(inv -> {
            clock.set(16_001L);
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());
        clock.set(1001L);
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "701:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1", 1000.0);

        worker.scan();

        verify(imClient, never()).sendPrivateMessage(any());
        assertEquals(16001.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1"));

        // Case 3: Valid 16000 (< 16001 -> accepted, next deadline computed from 16000 + 15000 = 31000!)
        flushDb();
        org.mockito.Mockito.doAnswer(inv -> {
            clock.set(16_000L);
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());
        clock.set(1001L);
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "701:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1", 1000.0);

        worker.scan();

        verify(imClient, times(1)).sendPrivateMessage(any());
        assertEquals("1|500|v3_1_1_ch1", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "701:2:1"));
        assertEquals(31_000.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1"));

        // Case 4: Same batch — task 702 sent while valid (12000), then slow send pushes clock to 17000 -> task 703 rejected!
        flushDb();
        IMClient imClientBatch = mock(IMClient.class);
        DeliveryAckTracker batchWorker = newAckTracker(imClientBatch, batchStore, mapper, offlinePush);
        AtomicLong batchClock = new AtomicLong(1001L);
        batchWorker.setClock(batchClock::get);

        PrivateMessage msg702 = new PrivateMessage();
        msg702.setId(702L); msg702.setSendId(1L); msg702.setRecvId(2L); msg702.setConvKey("1_2");
        msg702.setStatus(MessageStatus.PENDING.code()); msg702.setType(MessageType.TEXT.code()); msg702.setSendTime(new Date());
        PrivateMessage msg703 = new PrivateMessage();
        msg703.setId(703L); msg703.setSendId(1L); msg703.setRecvId(2L); msg703.setConvKey("1_2");
        msg703.setStatus(MessageStatus.PENDING.code()); msg703.setType(MessageType.TEXT.code()); msg703.setSendTime(new Date());

        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "702:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "702:2:1", 900.0);
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "703:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "703:2:1", 950.0);

        org.mockito.Mockito.doAnswer(inv -> {
            batchClock.set(12_000L);
            return Map.of(702L, msg702, 703L, msg703);
        }).when(batchStore).findPendingBatch(any());
        org.mockito.Mockito.doAnswer(inv -> {
            batchClock.set(17_000L); // slow send for 702 expires lease for 703!
            return null;
        }).when(imClientBatch).sendPrivateMessage(any());

        batchWorker.processDueTimeouts();

        verify(imClientBatch, times(1)).sendPrivateMessage(any());
        assertEquals("1|500|v3_1_1_ch1", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "702:2:1"));
        assertEquals(27_000.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "702:2:1"));
        assertEquals(16001.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "703:2:1"));

        // Case 5: Exhausted App task (attempt=2 >= maxRetries=2) — lease expired at 16001 -> NO cleanup & NO offlinePush!
        flushDb();
        OfflinePushService offlineExpired = mock(OfflinePushService.class);
        DeliveryAckTracker exhaustedWorker = newAckTracker(mock(IMClient.class), batchStore, mapper, offlineExpired);
        AtomicLong exhaustedClock = new AtomicLong(1001L);
        exhaustedWorker.setClock(exhaustedClock::get);

        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "701:2:1", "2|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1", 1000.0);
        org.mockito.Mockito.doAnswer(inv -> {
            exhaustedClock.set(16_001L);
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());
        exhaustedWorker.processDueTimeouts();
        verify(offlineExpired, never()).pushPrivate(any(), org.mockito.ArgumentMatchers.eq(true));
        assertNotNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "701:2:1"));

        // Case 6: Exhausted App task — Worker B reclaims at 16002, valid at 16005 -> succeeds and triggers offlinePush ONCE!
        OfflinePushService offlineWinner = mock(OfflinePushService.class);
        DeliveryAckTracker winnerWorker = newAckTracker(mock(IMClient.class), batchStore, mapper, offlineWinner);
        AtomicLong winnerClock = new AtomicLong(16_002L);
        winnerWorker.setClock(winnerClock::get);
        org.mockito.Mockito.doAnswer(inv -> {
            winnerClock.set(16_005L);
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());
        winnerWorker.processDueTimeouts();
        verify(offlineWinner, times(1)).pushPrivate(any(), org.mockito.ArgumentMatchers.eq(true));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "701:2:1"));

        // Case 7: ACK arrives while Worker is fetching -> RECORD_RETRY_DISPATCH returns -1 and stops send!
        flushDb();
        IMClient imClientAcked = mock(IMClient.class);
        DeliveryAckTracker ackRaceWorker = newAckTracker(imClientAcked, batchStore, mapper, mock(OfflinePushService.class));
        AtomicLong ackClock = new AtomicLong(1001L);
        ackRaceWorker.setClock(ackClock::get);
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "701:2:1", "0|500|v3_1_1_ch1");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "701:2:1", 1000.0);
        org.mockito.Mockito.doAnswer(inv -> {
            ackClock.set(2000L);
            ackRaceWorker.acknowledgeBatch(List.of(ack(2L, 1, List.of(701L), "v3_1_1_ch1")));
            return Map.of(701L, msg);
        }).when(batchStore).findPendingBatch(any());
        ackRaceWorker.processDueTimeouts();
        verify(imClientAcked, never()).sendPrivateMessage(any());
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "701:2:1"));
    }

    @Test
    void p4fix3_02_p102_realLua_legacyTimestampCannotOverrideOrAckNewSeqOrV3ConnGen() {
        DeliveryAckTracker tracker = newAckTracker(mock(IMClient.class), mock(PrivateMessageBatchStore.class),
                mock(PrivateMessageMapper.class), mock(OfflinePushService.class));
        tracker.setClock(() -> 5000L);

        // 1. Exact P1-02 reproduction: META has seq-based "2_1_new", stale ACK carries legacy ms timestamp "1700000000000_1_old"
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "801:2:1", "0|1001|2_1_new");
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "801:2:1", 20_000.0);

        // Without authoritative activeConnGen pointing to the old timestamp, legacy ts vs legacy seq MUST be rejected!
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(801L), "1700000000000_1_old")));
        assertEquals("0|1001|2_1_new", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "801:2:1"),
                "Legacy timestamp ACK must NOT clear seq-based META");
        assertNotNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "801:2:1"));

        // Stale TRACK with legacy timestamp must NOT overwrite "2_1_new"
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(801L, 2L, 1, "1700000000000_1_old")));
        assertEquals("0|1001|2_1_new", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "801:2:1"));

        // 2. When authoritative activeConnGen IS "2_1_new", stale timestamp is still rejected and "2_1_new" ACK succeeds
        redis.opsForValue().set(IMRedisKey.userConnGenKey(2L, 1), "2_1_new");
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(801L), "1700000000000_1_old")));
        assertEquals("0|1001|2_1_new", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "801:2:1"));
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(801L), "2_1_new")));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "801:2:1"));

        // 3. Versioned v3 format ("v3_1_1_chA") strictly beats legacy timestamp AND legacy seq
        redis.opsForValue().set(IMRedisKey.userConnGenKey(2L, 1), "v3_1_1_chA");
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(802L, 2L, 1, "v3_1_1_chA")));
        assertEquals("0|5000|v3_1_1_chA", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "802:2:1"));

        // Legacy timestamp & legacy seq ACK/TRACK cannot touch v3_1_1_chA
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(802L, 2L, 1, "1700000000000_99_old")));
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(802L), "1700000000000_99_old")));
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(802L), "9999_1_old")));
        assertEquals("0|5000|v3_1_1_chA", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "802:2:1"));

        // Newer v3_2_2_chB overrides v3_1_1_chA, and v3_1_1_chA cannot downgrade or ACK v3_2_2_chB
        redis.opsForValue().set(IMRedisKey.userConnGenKey(2L, 1), "v3_2_2_chB");
        tracker.trackBatch(List.of(new DeliveryAckTracker.TrackItem(802L, 2L, 1, "v3_2_2_chB")));
        assertEquals("0|5000|v3_2_2_chB", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "802:2:1"));
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(802L), "v3_1_1_chA")));
        assertEquals("0|5000|v3_2_2_chB", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "802:2:1"));
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(802L), "v3_2_2_chB")));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "802:2:1"));

        // 4. Web ACK does not clear App task (independent multi-terminal tracking preserved)
        tracker.trackBatch(List.of(
                new DeliveryAckTracker.TrackItem(803L, 2L, IMTerminalType.WEB.code(), "v3_10_1_web"),
                new DeliveryAckTracker.TrackItem(803L, 2L, IMTerminalType.APP.code(), "v3_11_1_app")
        ));
        tracker.acknowledgeBatch(List.of(ack(2L, IMTerminalType.WEB.code(), List.of(803L), "v3_10_1_web")));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "803:2:0"));
        assertEquals("0|5000|v3_11_1_app", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "803:2:1"));
    }

    @Test
    void p4fix3_04_p204_realLua_1000PendingStableCursorCrossInstanceBackfillCasAndEqualCountDiff() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore instanceA = new PrivateMessageBatchStore(redis, jdbc, null, null);
        PrivateMessageBatchStore instanceB = new PrivateMessageBatchStore(redis, jdbc, null, null);
        ReadPositionStore readStore = new ReadPositionStore(redis, jdbc);

        // 1. Equal-cardinality different-members detection: PENDING_IDS={10, 20}, PENDING_META={10, 999} (both size 2!)
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "10", 10.0);
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "20", 20.0);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "10", "1:2:1_2|1");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "999", "9:9:9_9|9");
        redis.opsForZSet().add(PrivateMessageBatchStore.pendingDirKey(1L, 2L), "10", 10.0);

        assertTrue(instanceA.hasUnindexedLegacyPending(),
                "Equal count (2==2) with different members MUST be detected as unindexed!");
        // ReadPositionStore shares the verified health: conv 1:2 clamped at 10-1=9, unrelated conv 3:4 clamped at 20-1=19 (not 100!)
        assertEquals(19L, readStore.computeSafeReadBound(3L, 4L, 100L),
                "Unverified gap at ID 20 must clamp safeBound to 19");
        assertEquals(15L, readStore.computeSafeReadBound(3L, 4L, 15L),
                "Unrelated conv below unindexed ID 20 can still advance safely to 15");

        // 2. 1000 legacy Pending items (IDs 1..1000), page size 200, page 1 retained permanently, item 50 corrupted
        flushDb();
        for (int i = 1; i <= 1000; i++) {
            String idStr = Integer.toString(i);
            redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, idStr, i);
            if (i == 50) {
                redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, idStr, "{corrupted-json");
            } else {
                PrivateMessage m = new PrivateMessage();
                m.setId((long) i);
                m.setSeqNo((long) i);
                m.setSendId(10L);
                m.setRecvId(20L);
                m.setConvKey("10_20");
                m.setLocalId("loc_" + i);
                redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, idStr, JSON.toJSONString(m));
            }
        }

        // Instance A runs pages 1 & 2 (IDs 1..200 and 201..400), page 1 stays in PENDING_IDS!
        PrivateMessageBatchStore.LegacyPendingBackfillReport p1 = instanceA.backfillLegacyPendingIndexes(200);
        assertEquals(200, p1.scanned());
        assertEquals(199, p1.backfilled());
        assertEquals(1, p1.unrecoverable());
        assertEquals("200", redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR));

        PrivateMessageBatchStore.LegacyPendingBackfillReport p2 = instanceA.backfillLegacyPendingIndexes(200);
        assertEquals(200, p2.scanned());
        assertEquals(200, p2.backfilled());
        assertEquals("400", redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR));

        // Simulate concurrent flush removing ID 405 from PENDING + PENDING_IDS before Instance B runs page 3
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "405");
        redis.opsForZSet().remove(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "405");

        // Instance B resumes from persisted cursor 400 across remaining pages (401..1000)
        int totalBackfilledB = 0;
        for (int round = 0; round < 5; round++) {
            PrivateMessageBatchStore.LegacyPendingBackfillReport r = instanceB.backfillLegacyPendingIndexes(200);
            totalBackfilledB += r.backfilled();
            if (redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR) == null) {
                break;
            }
        }
        assertEquals(599, totalBackfilledB, "All 599 remaining valid items across pages 3..5 backfilled by instance B");
        assertNull(redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR));
        // Concurrently flushed ID 405 MUST NOT have phantom META or DIR recreated!
        assertNull(redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "405"));
        assertNull(redis.opsForZSet().score(PrivateMessageBatchStore.pendingDirKey(10L, 20L), "405"));
        // Item 999 has META, DIR, AND PENDING_LOCAL_ID index!
        assertEquals("10:20:10_20|999", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "999"));
        assertEquals("999", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "10_20:10:loc_999"));
        // Corrupted item 50 is preserved and flagged in anomalies -> health reports unhealthy with minUnindexedId=50
        assertEquals("{corrupted-json", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "50"));
        assertNotNull(redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES, "50"));
        assertTrue(instanceB.hasUnindexedLegacyPending());
        assertEquals(49L, readStore.computeSafeReadBound(30L, 40L, 100L),
                "Unresolved anomaly at ID 50 clamps unrelated conv above 50 until resolved");

        // Once corrupted item 50 is resolved/removed and re-verified, health becomes clean!
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "50");
        redis.opsForZSet().remove(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "50");
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES, "50");
        PrivateMessageBatchStore.PendingIndexHealth health = instanceB.verifyPendingIndexIntegrity();
        assertTrue(health.healthy());
        assertFalse(instanceB.hasUnindexedLegacyPending());
        assertEquals(100L, readStore.computeSafeReadBound(30L, 40L, 100L));
    }

    @Test
    void p4fix3_04_p202_p203_realLua_longTermIdempotencyBeyond500BacklogLockExpiryDlqAndArchiveFailure() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, jdbc, null, null);

        // Seed ID & seq counters
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "1000");
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":101_202", "1000");

        // 1. Enqueue friend tip (id=1001, seq=1001) + 600 subsequent messages in same direction (backlog > 500!)
        PrivateMessage tip = new PrivateMessage();
        tip.setSendId(101L);
        tip.setRecvId(202L);
        tip.setConvKey("101_202");
        tip.setLocalId("friend_evt_old_1");
        tip.setType(MessageType.TIP_TEXT.code());
        tip.setStatus(MessageStatus.PENDING.code());
        tip.setContent("你们已经成为好友");
        tip.setSendTime(new Date());
        String tipIdempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "friend_evt_old_1");

        String lockTok = "tok-initial";
        assertTrue(store.tryAcquireIdempFallbackLock(tipIdempKey, lockTok, 10_000L));
        boolean created = store.enqueueNewIdempotentWithDelivery(
                tip, RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":101_202",
                RedisKey.IM_PRIVATE_MESSAGE_MAX_ID + ":101_202", 86400L,
                tipIdempKey, "h1", 86400L, null, 0L, "",
                PrivateMessageBatchStore.idempFallbackLockKey(tipIdempKey), lockTok, () -> {});
        assertTrue(created);
        assertEquals(1001L, tip.getId());
        assertEquals(1001L, tip.getSeqNo());
        store.releaseIdempFallbackLock(tipIdempKey, lockTok);

        // Enqueue 600 newer messages in the same direction (pushing tip past top 500!)
        for (int i = 0; i < 600; i++) {
            PrivateMessage filler = new PrivateMessage();
            filler.setSendId(101L);
            filler.setRecvId(202L);
            filler.setConvKey("101_202");
            filler.setLocalId("filler_" + i);
            filler.setType(MessageType.TEXT.code());
            filler.setStatus(MessageStatus.PENDING.code());
            filler.setContent("msg-" + i);
            filler.setSendTime(new Date());
            store.enqueueNew(filler, RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":101_202",
                    RedisKey.IM_PRIVATE_MESSAGE_MAX_ID + ":101_202", 86400L, () -> {});
        }

        // Simulate 24h Redis idempotency cache EXPIRY!
        redis.delete(tipIdempKey);

        // Direct PENDING_LOCAL_ID index finds tip in O(1) even with 600 newer messages!
        PrivateMessageBatchStore.ExistingMessageLookupResult foundDirect =
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "friend_evt_old_1", MessageType.TIP_TEXT.code());
        assertEquals(PrivateMessageBatchStore.LookupStatus.FOUND, foundDirect.status());
        assertTrue(foundDirect.fromUnpublishedStaging());
        assertEquals(1001L, foundDirect.message().getId());
        assertEquals(1001L, foundDirect.message().getSeqNo());

        // Even if PENDING_LOCAL_ID were missing (legacy unindexed pending), bounded cursor scan finds beyond 500!
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "101_202:101:friend_evt_old_1");
        PrivateMessageBatchStore.ExistingMessageLookupResult foundLegacyCursor =
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "friend_evt_old_1", MessageType.TIP_TEXT.code());
        assertEquals(PrivateMessageBatchStore.LookupStatus.FOUND, foundLegacyCursor.status());
        assertEquals(1001L, foundLegacyCursor.message().getId());
        assertEquals(1001L, foundLegacyCursor.message().getSeqNo());

        // 2. P2-02 Lock expiry / lost ownership: Lua atomically rejects enqueue with CODE_LOCK_LOST (-4)!
        String newIdempKey = PrivateMessageBatchStore.buildIdempotencyKey("101_202", 101L, "friend_evt_lock_lost");
        assertTrue(store.tryAcquireIdempFallbackLock(newIdempKey, "owner-B", 10_000L));
        PrivateMessage dupAttempt = new PrivateMessage();
        dupAttempt.setSendId(101L);
        dupAttempt.setRecvId(202L);
        dupAttempt.setConvKey("101_202");
        dupAttempt.setLocalId("friend_evt_lock_lost");
        dupAttempt.setType(MessageType.TIP_TEXT.code());
        dupAttempt.setStatus(MessageStatus.PENDING.code());
        dupAttempt.setSendTime(new Date());
        long counterBefore = Long.parseLong(redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                store.enqueueNewIdempotentWithDelivery(
                        dupAttempt, RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":101_202",
                        RedisKey.IM_PRIVATE_MESSAGE_MAX_ID + ":101_202", 86400L,
                        newIdempKey, "h2", 86400L, null, 0L, "",
                        PrivateMessageBatchStore.idempFallbackLockKey(newIdempKey), "stale-owner-A", () -> {}));
        assertEquals(counterBefore, Long.parseLong(redis.opsForValue().get(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER)),
                "Lost lock ownership MUST NOT increment ID counter");
        // Releasing with wrong token does NOT unlock owner-B!
        store.releaseIdempFallbackLock(newIdempKey, "stale-owner-A");
        assertTrue(store.isIdempFallbackLockOwned(newIdempKey, "owner-B"));

        // 3. P2-03 Unresolved DLQ recall notice lookup + Archive DB failure returns INDETERMINATE (NOT NOT_FOUND!)
        PrivateMessage dlqRecall = new PrivateMessage();
        dlqRecall.setId(2050L);
        dlqRecall.setSeqNo(2050L);
        dlqRecall.setSendId(101L);
        dlqRecall.setRecvId(202L);
        dlqRecall.setConvKey("101_202");
        dlqRecall.setLocalId("recall_999");
        dlqRecall.setType(MessageType.RECALL.code());
        dlqRecall.setContent("{\"id\":999,\"tip\":\"recalled\"}");
        PrivateMessageBatchStore.PoisonMessageRecord poisonRec = new PrivateMessageBatchStore.PoisonMessageRecord(
                2050L, dlqRecall, JSON.toJSONString(dlqRecall), "db error", System.currentTimeMillis(), 0);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_DLQ, "2050", JSON.toJSONString(poisonRec));
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID, "101_202:101:recall_999", "2050");

        PrivateMessageBatchStore.ExistingMessageLookupResult dlqHit =
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_999", MessageType.RECALL.code());
        assertEquals(PrivateMessageBatchStore.LookupStatus.FOUND, dlqHit.status());
        assertTrue(dlqHit.fromUnpublishedStaging());
        assertEquals(2050L, dlqHit.message().getId());

        // Archive query throws transient error -> MUST return INDETERMINATE (NEVER NOT_FOUND!)
        when(jdbc.queryForList(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("101_202"),
                org.mockito.ArgumentMatchers.eq(101L),
                org.mockito.ArgumentMatchers.eq("recall_missing_888")))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("archive db connection timeout"));
        PrivateMessageBatchStore.ExistingMessageLookupResult archiveFail =
                store.findArchivedByLocalIdStrict("101_202", 101L, "recall_missing_888", MessageType.RECALL.code());
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE, archiveFail.status());

        // Archive recovers and returns the recall notice -> returns FOUND with exact ID & seqNo!
        org.mockito.Mockito.reset(jdbc);
        when(jdbc.queryForList(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("101_202"),
                org.mockito.ArgumentMatchers.eq(101L),
                org.mockito.ArgumentMatchers.eq("recall_missing_888")))
                .thenReturn(List.of(Map.of(
                        "id", 3088L, "seq_no", 888L, "send_id", 101L, "recv_id", 202L,
                        "conv_key", "101_202", "local_id", "recall_missing_888",
                        "content", "{\"id\":888,\"tip\":\"recalled\"}", "type", MessageType.RECALL.code(),
                        "status", MessageStatus.PENDING.code(), "send_time", new Date())));
        PrivateMessageBatchStore.ExistingMessageLookupResult archiveRecovered =
                store.findArchivedByLocalIdStrict("101_202", 101L, "recall_missing_888", MessageType.RECALL.code());
        assertEquals(PrivateMessageBatchStore.LookupStatus.FOUND, archiveRecovered.status());
        assertEquals(3088L, archiveRecovered.message().getId());
        assertEquals(888L, archiveRecovered.message().getSeqNo());
    }

    @Test
    void p4fix4_02_p102_p103_realLua_orphanQuarantineAndCancellation() {
        IMClient imClient = mock(IMClient.class);
        PrivateMessageBatchStore batchStore = mock(PrivateMessageBatchStore.class);
        PrivateMessageMapper mapper = mock(PrivateMessageMapper.class);
        OfflinePushService offlinePush = mock(OfflinePushService.class);

        PrivateMessage msg4 = new PrivateMessage();
        msg4.setId(4L); msg4.setSendId(1L); msg4.setRecvId(5L); msg4.setConvKey("1_5");
        msg4.setStatus(MessageStatus.PENDING.code()); msg4.setType(MessageType.TEXT.code()); msg4.setSendTime(new Date());
        PrivateMessage msg5 = new PrivateMessage();
        msg5.setId(5L); msg5.setSendId(1L); msg5.setRecvId(2L); msg5.setConvKey("1_2");
        msg5.setStatus(MessageStatus.PENDING.code()); msg5.setType(MessageType.TEXT.code()); msg5.setSendTime(new Date());
        when(batchStore.findPendingBatch(any())).thenReturn(Map.of(4L, msg4, 5L, msg5));

        DeliveryAckTracker tracker = newAckTracker(imClient, batchStore, mapper, offlinePush);
        tracker.setClock(() -> 1001L);

        // --- P1-02 Case 1: Key type failure preserves source in WAIT_V2 ---
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:3", 1.0);
        redis.opsForValue().set(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "wrong-type-string");
        tracker.processDueTimeouts();
        assertEquals(1.0, redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:3"),
                "When isolation target has wrong key type, source record MUST be preserved in WAIT_V2");

        // --- P1-02 Case 2: Orphan quarantined with original score & head anomalies do NOT block valid tasks behind them ---
        redis.delete(RedisKey.IM_DELIVERY_ACK_ANOMALIES);
        tracker.setScanBatchSize(2);
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:4", 2.0);
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:5", 3.0); // 3 head orphans > scanBatchSize(2)!
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "5:2:1", 4.0); // valid task behind head orphans
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "5:2:1", "0|500|v3_1_1_ch");

        tracker.processDueTimeouts();
        assertNull(redis.opsForZSet().score(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:3"));
        Object anomaly = redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:1:2:3");
        assertNotNull(anomaly, "Orphan WAIT_V2 member must be quarantined to ANOMALIES instead of silently deleted");
        assertTrue(anomaly.toString().startsWith("missing_meta|1|1001|aid="),
                "Expected missing_meta|1|1001|aid=<id>, got: " + anomaly);
        String originalAnomalyPayload = anomaly.toString();
        // Valid task 5:2:1 behind 3 head orphans MUST have been claimed and resent!
        verify(imClient, times(1)).sendPrivateMessage(any());
        assertEquals("1|500|v3_1_1_ch", redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_META, "5:2:1"));

        // --- P1-02 Case 3: Repeated isolation preserves original score & anomalyId (idempotent) ---
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "1:2:3", 99.0);
        tracker.setClock(() -> 2000L);
        tracker.processDueTimeouts();
        assertEquals(originalAnomalyPayload,
                redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:1:2:3"),
                "Repeated isolation must preserve the original quarantined deadline, reason & anomalyId");

        // --- P1-02 Case 4: ACK arrives before claim -> no anomaly; ACK after isolation cleans anomaly ---
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "9:2:1", 5.0);
        tracker.acknowledgeBatch(List.of(ack(2L, 1, List.of(9L), "v3_2_1_ch")));
        tracker.processDueTimeouts();
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:9:2:1"));
        // ACK after isolation cleans claim:1:2:4
        tracker.acknowledgeBatch(List.of(ack(2L, 4, List.of(1L), "v3_2_1_ch")));
        assertNull(redis.opsForHash().get(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:1:2:4"));

        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "12:2:1", 99.0);
        tracker.processDueTimeouts();
        assertTrue(redis.opsForHash().hasKey(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:12:2:1"));
        tracker.cancelMessage(12L, 2L);
        assertFalse(redis.opsForHash().hasKey(RedisKey.IM_DELIVERY_ACK_ANOMALIES, "claim:12:2:1"));
    }

    @Test
    void v2DoesNotConsumeOrWaitForLegacyQueue() {
        DeliveryAckTracker tracker = newAckTracker(mock(IMClient.class), mock(PrivateMessageBatchStore.class),
                mock(PrivateMessageMapper.class), mock(OfflinePushService.class));
        String old = "im:message:private:ack:wait";
        redis.opsForZSet().add(old, "10:2:1:33", 1);
        redis.opsForZSet().add(RedisKey.IM_DELIVERY_ACK_WAIT_V2, "10:2:1", 2);
        redis.opsForHash().put(RedisKey.IM_DELIVERY_ACK_META, "10:2:1", "0|1|v3_2_1_new");
        assertEquals(1L, tracker.getPendingAckCount());
        assertEquals(List.of("10:2:1", "0|1|v3_2_1_new|tok|15100"), tracker.claimDueOnce(100, "tok"));
        tracker.cancelMessage(10L, 2L);
        assertEquals(0L, tracker.getPendingAckCount());
        assertEquals(1.0, redis.opsForZSet().score(old, "10:2:1:33"));
    }

    @Test
    void p4fix4_04_p201_p202_realLua_2001BacklogResumableCheckDirectionScopeAndSnapshotInvalidation() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore instanceA = new PrivateMessageBatchStore(redis, jdbc, null, null);
        PrivateMessageBatchStore instanceB = new PrivateMessageBatchStore(redis, jdbc, null, null);
        ReadPositionStore readStore = new ReadPositionStore(redis, jdbc);

        // --- Part A (P2-02): Post-snapshot equal-cardinality swap & missing direction index & rollout disable ---
        // Put 10 in 5:6 and 20 in 1:2 so removing 20 from pendingDir(1:2) leaves pendingDir(1:2) empty and isolates 20!
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "10", 10.0);
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, "20", 20.0);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "10", "5:6:5_6|1");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "20", "1:2:1_2|2");
        redis.opsForZSet().add(PrivateMessageBatchStore.pendingDirKey(5L, 6L), "10", 10.0);
        redis.opsForZSet().add(PrivateMessageBatchStore.pendingDirKey(1L, 2L), "20", 20.0);

        PrivateMessageBatchStore.PendingIndexHealth health = instanceA.verifyPendingIndexIntegrity();
        assertTrue(health.healthy());
        assertTrue(health.published());
        assertFalse(instanceA.hasUnindexedLegacyPending());

        // 1. Version-bypassing equal-cardinality swap: META {10,20} -> {10,999}
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "20");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "999", "9:9:9_9|9");
        assertTrue(instanceA.hasUnindexedLegacyPending(),
                "Post-snapshot equal-cardinality META swap ({10,20} -> {10,999}) MUST invalidate/fail health check");
        assertEquals(19L, readStore.computeSafeReadBound(3L, 4L, 100L),
                "Unknown-ownership gap at 20 MUST clamp unrelated direction safeBound to 19");

        // 2. Restore META, re-verify, then delete direction index for 20 (known ownership 1:2!)
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "999");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "20", "1:2:1_2|2");
        assertTrue(instanceA.verifyPendingIndexIntegrity().healthy());
        redis.opsForZSet().remove(PrivateMessageBatchStore.pendingDirKey(1L, 2L), "20");
        // Missing dir index on 1:2 caught immediately for 1:2 and global; unrelated 3:4 NOT blocked!
        assertTrue(instanceA.hasUnindexedLegacyPendingForConv(1L, 2L));
        assertEquals(19L, readStore.computeSafeReadBound(1L, 2L, 100L));
        assertFalse(instanceA.hasUnindexedLegacyPendingForConv(3L, 4L),
                "Locatable direction gap in 1:2 MUST NOT block unrelated conversation 3:4");
        assertEquals(100L, readStore.computeSafeReadBound(3L, 4L, 100L));

        // 3. Concurrent write during verification bumps INDEX_VERSION -> refuses to publish stale snapshot!
        redis.opsForZSet().add(PrivateMessageBatchStore.pendingDirKey(1L, 2L), "20", 20.0);
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "100");
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":1_2", "10");
        redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH);
        PrivateMessageBatchStore.BoundedHealthCheckResult step1 = instanceA.runBoundedPendingIndexCheck(1);
        assertTrue(step1.lockAcquired());
        assertFalse(step1.roundCompleted());
        // Concurrent enqueueNew atomically increments IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION!
        PrivateMessage concurrentMsg = new PrivateMessage();
        concurrentMsg.setSendId(1L); concurrentMsg.setRecvId(2L); concurrentMsg.setConvKey("1_2");
        concurrentMsg.setContent("concurrent"); concurrentMsg.setType(MessageType.TEXT.code());
        concurrentMsg.setStatus(MessageStatus.PENDING.code()); concurrentMsg.setSendTime(new Date());
        instanceA.enqueueNew(concurrentMsg, RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":1_2",
                RedisKey.IM_PRIVATE_MESSAGE_MAX_ID + ":1_2", 3600L, () -> {});
        // Next step detects version change, resets and finishes cleanly on new version!
        PrivateMessageBatchStore.BoundedHealthCheckResult step2 = instanceA.runBoundedPendingIndexCheck(10);
        assertTrue(step2.roundCompleted());
        assertTrue(step2.snapshotPublished());
        assertEquals(PrivateMessageBatchStore.getIndexVersion(redis),
                redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH, "version"));

        // 4. Rolling upgrade old-writer guard: disabling snapshot trust prevents publishing/trusting cached snapshot
        try {
            PrivateMessageBatchStore.setGlobalPendingIndexHealthSnapshotTrusted(false);
            redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH);
            PrivateMessageBatchStore.PendingIndexHealth untrusted = instanceA.verifyPendingIndexIntegrity();
            assertTrue(untrusted.healthy());
            assertFalse(untrusted.published(), "Snapshot must NOT be published while untrusted during rolling upgrade");
            assertEquals(0L, redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH));
        } finally {
            PrivateMessageBatchStore.setGlobalPendingIndexHealthSnapshotTrusted(true);
        }

        // --- Part B (P2-01): 2001 healthy backlog + mutex lock + task restart + snapshot expiry + unrelated progress ---
        flushDb();
        String dir1020 = PrivateMessageBatchStore.pendingDirKey(10L, 20L);
        Map<String, String> metaBatch = new java.util.HashMap<>(2048);
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples = new java.util.HashSet<>(2048);
        for (int id = 1; id <= 2001; id++) {
            String s = Integer.toString(id);
            tuples.add(org.springframework.data.redis.core.ZSetOperations.TypedTuple.of(s, (double) id));
            metaBatch.put(s, "10:20:10_20|" + id);
        }
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, tuples);
        redis.opsForZSet().add(dir1020, tuples);
        redis.opsForHash().putAll(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, metaBatch);

        // Before snapshot exists, >2000 backlog conservatively blocks unrelated 30:40
        assertEquals(0L, readStore.computeSafeReadBound(30L, 40L, 5000L));

        // Multi-instance mutex: foreign owner token prevents concurrent check AND is not released by loser!
        redis.opsForValue().set(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK, "foreign-owner-token");
        PrivateMessageBatchStore.BoundedHealthCheckResult blocked = instanceA.runBoundedPendingIndexCheck(500);
        assertFalse(blocked.lockAcquired());
        assertEquals("foreign-owner-token",
                redis.opsForValue().get(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK));
        redis.delete(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK);

        // Instance A scans pages 1..2 (IDs 1..1000), then "restarts" and Instance B resumes from persistent cursor!
        PrivateMessageBatchStore.BoundedHealthCheckResult r1 = instanceA.runBoundedPendingIndexCheck(500);
        PrivateMessageBatchStore.BoundedHealthCheckResult r2 = instanceA.runBoundedPendingIndexCheck(500);
        assertTrue(r1.lockAcquired() && !r1.roundCompleted());
        assertTrue(r2.lockAcquired() && !r2.roundCompleted());
        assertEquals("1000", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "cursor"));
        assertNull(redis.opsForValue().get(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK),
                "Lock must be released by owner token after each step");

        // Instance B resumes from cursor=1000 through 2001 and publishes healthy snapshot!
        PrivateMessageBatchStore.BoundedHealthCheckResult r3 = instanceB.runBoundedPendingIndexCheck(500);
        PrivateMessageBatchStore.BoundedHealthCheckResult r4 = instanceB.runBoundedPendingIndexCheck(500);
        PrivateMessageBatchStore.BoundedHealthCheckResult r5 = instanceB.runBoundedPendingIndexCheck(500);
        assertFalse(r3.roundCompleted());
        assertFalse(r4.roundCompleted());
        assertTrue(r5.roundCompleted() && r5.snapshotPublished());

        // Unrelated conversation 30:40 IMMEDIATELY resumes advancing over 2001-item backlog!
        assertFalse(instanceB.hasUnindexedLegacyPendingForConv(30L, 40L));
        assertEquals(5000L, readStore.computeSafeReadBound(30L, 40L, 5000L));

        // Simulate 30s snapshot expiry -> conservatively blocks again until next background check re-publishes!
        redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH);
        assertEquals(0L, readStore.computeSafeReadBound(30L, 40L, 5000L));
        for (int i = 0; i < 6; i++) {
            if (instanceB.runBoundedPendingIndexCheck(500).roundCompleted()) {
                break;
            }
        }
        assertEquals(5000L, readStore.computeSafeReadBound(30L, 40L, 5000L));
    }

    @Test
    void p4fix4_05_p203_realRedis_pendingDlqAndArchiveCorruptOrMismatchedIdentityReturnIndeterminate() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, jdbc, null, null);

        // 1. Pending O(1) index pointing to corrupt JSON -> INDETERMINATE (NOT NOT_FOUND!)
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "101_202:101:recall_500", "5001");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "5001", "{corrupt-json");
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_500", MessageType.RECALL.code()).status());

        // 2. Pending O(1) index pointing to wrong type / missing convKey -> INDETERMINATE!
        PrivateMessage wrongType = new PrivateMessage();
        wrongType.setId(5001L); wrongType.setSendId(101L); wrongType.setRecvId(202L);
        wrongType.setConvKey("101_202"); wrongType.setLocalId("recall_500");
        wrongType.setType(MessageType.TEXT.code());
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "5001", JSON.toJSONString(wrongType));
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_500", MessageType.RECALL.code()).status());

        // 3. DLQ O(1) index pointing to missing payload / corrupt record -> INDETERMINATE!
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "101_202:101:recall_500");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID, "101_202:101:recall_500", "5002");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_DLQ, "5002", "{bad-dlq-json");
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_500", MessageType.RECALL.code()).status());

        // 4. Archive DB row with wrong type, wrong receiver, or missing seqNo -> ALL INDETERMINATE (NOT NOT_FOUND!)
        when(jdbc.queryForList(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.eq("101_202"),
                org.mockito.ArgumentMatchers.eq(101L),
                org.mockito.ArgumentMatchers.eq("recall_500")))
                .thenReturn(List.of(Map.of(
                        "id", 5003L, "seq_no", 88L, "send_id", 101L, "recv_id", 202L,
                        "conv_key", "101_202", "local_id", "recall_500",
                        "content", "{\"id\":500}", "type", MessageType.TEXT.code())));
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findArchivedByLocalIdStrict("101_202", 101L, "recall_500", MessageType.RECALL.code()).status());

        // 5. Pending / Archive wrong receiver (999) or missing seqNo -> INDETERMINATE!
        PrivateMessage wrongRecvPending = new PrivateMessage();
        wrongRecvPending.setId(5004L); wrongRecvPending.setSeqNo(89L);
        wrongRecvPending.setSendId(101L); wrongRecvPending.setRecvId(999L);
        wrongRecvPending.setConvKey("101_202"); wrongRecvPending.setLocalId("recall_501");
        wrongRecvPending.setType(MessageType.RECALL.code()); wrongRecvPending.setContent("{\"id\":501}");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "101_202:101:recall_501", "5004");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "5004", JSON.toJSONString(wrongRecvPending));
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_501", MessageType.RECALL.code()).status());

        PrivateMessage missingSeqPending = new PrivateMessage();
        missingSeqPending.setId(5005L); missingSeqPending.setSeqNo(null);
        missingSeqPending.setSendId(101L); missingSeqPending.setRecvId(202L);
        missingSeqPending.setConvKey("101_202"); missingSeqPending.setLocalId("recall_502");
        missingSeqPending.setType(MessageType.RECALL.code()); missingSeqPending.setContent("{\"id\":502}");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID, "101_202:101:recall_502", "5005");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "5005", JSON.toJSONString(missingSeqPending));
        assertEquals(PrivateMessageBatchStore.LookupStatus.INDETERMINATE,
                store.findPendingOrDlqByLocalIdStrict("101_202", 101L, 202L, "recall_502", MessageType.RECALL.code()).status());
    }

    @Test
    void p4fix5_03_p201_realLua_continuousWritesAndFlushesMustNotStarvePendingHealthCheck() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore instanceA = new PrivateMessageBatchStore(redis, jdbc, null, null);
        PrivateMessageBatchStore instanceB = new PrivateMessageBatchStore(redis, jdbc, null, null);
        ReadPositionStore readStore = new ReadPositionStore(redis, jdbc);

        // --- Case 1: 2001 complete backlog + continuous high-ID inserts & low-ID flushes between EVERY page ---
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "2001");
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":10_20", "2001");
        String dir1020 = PrivateMessageBatchStore.pendingDirKey(10L, 20L);
        Map<String, String> metaBatch = new java.util.HashMap<>(2048);
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> tuples = new HashSet<>(2048);
        for (int id = 1; id <= 2001; id++) {
            String s = Integer.toString(id);
            tuples.add(org.springframework.data.redis.core.ZSetOperations.TypedTuple.of(s, (double) id));
            metaBatch.put(s, "10:20:10_20|" + id);
        }
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, tuples);
        redis.opsForZSet().add(dir1020, tuples);
        redis.opsForHash().putAll(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, metaBatch);

        boolean completed = false;
        long prevCursor = 0L;
        for (int step = 1; step <= 10; step++) {
            // Simulate process restart on step 3 (switch from instanceA to instanceB!) and snapshot TTL expiry mid-round
            PrivateMessageBatchStore worker = (step <= 2) ? instanceA : instanceB;
            if (step == 3) {
                redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH);
            }
            PrivateMessageBatchStore.BoundedHealthCheckResult res = worker.runBoundedPendingIndexCheck(500);
            assertTrue(res.lockAcquired());
            if (res.roundCompleted()) {
                assertTrue(res.snapshotPublished(), "Completed round must publish healthy snapshot");
                completed = true;
                break;
            }
            Object curObj = redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "cursor");
            long cur = curObj == null ? 0L : Long.parseLong(curObj.toString());
            assertTrue(cur >= prevCursor + 500 || cur == 2001L,
                    "Cursor MUST advance by full page without resetting under continuous writes, step=" + step + " cur=" + cur + " prev=" + prevCursor);
            // Mid-round partial verified progress reuse: target <= cur advances, target > cur clamps at cur!
            if (step == 2) {
                assertEquals(500L, readStore.computeSafeReadBound(30L, 40L, 500L));
                assertEquals(1000L, readStore.computeSafeReadBound(30L, 40L, 5000L));
            }
            prevCursor = cur;

            // Insert new high-ID message via enqueueNew (above watermark 2001)
            PrivateMessage high = new PrivateMessage();
            high.setSendId(10L); high.setRecvId(20L); high.setConvKey("10_20");
            high.setContent("live-" + step); high.setType(MessageType.TEXT.code());
            high.setStatus(MessageStatus.PENDING.code()); high.setSendTime(new Date());
            instanceA.enqueueNew(high, RedisKey.IM_PRIVATE_MESSAGE_MAX_SEQ + ":10_20",
                    RedisKey.IM_PRIVATE_MESSAGE_MAX_ID + ":10_20", 3600L, () -> {});

            // Flush a low-ID message via ackFlushedMessages (inside scanned range <= 2001)
            PrivateMessage low = new PrivateMessage();
            low.setId((long) step); low.setSendId(10L); low.setRecvId(20L); low.setConvKey("10_20");
            instanceA.ackFlushedMessages(List.of(low));
        }
        assertTrue(completed, "Pending health check MUST complete under continuous inserts and flushes");
        assertEquals(5000L, readStore.computeSafeReadBound(30L, 40L, 5000L),
                "Unrelated conversation 30:40 must resume advancing after continuous-write round completes");

        // --- Case 2: Lock expiration takeover -> old executor MUST NOT overwrite newer progress or publish stale snapshot ---
        flushDb();
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, tuples);
        redis.opsForZSet().add(dir1020, tuples);
        redis.opsForHash().putAll(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, metaBatch);

        // Step 1 advances cursor to 500
        assertFalse(instanceA.runBoundedPendingIndexCheck(500).roundCompleted());
        assertEquals("500", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "cursor"));
        // Step 2 on stale instanceA pauses before commit; lock expires & instanceB takes over and advances to 1000 & 1500!
        PrivateMessageBatchStore.BoundedHealthCheckResult staleCommit = instanceA.runBoundedPendingIndexCheck(500, () -> {
            redis.delete(RedisKey.IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK);
            assertTrue(instanceB.runBoundedPendingIndexCheck(500).lockAcquired());
            assertTrue(instanceB.runBoundedPendingIndexCheck(500).lockAcquired());
        }, null);
        assertFalse(staleCommit.roundCompleted());
        assertEquals("1500", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "cursor"),
                "Stale executor whose lock expired MUST NOT overwrite instanceB's newer cursor 1500 with 1000");

        // --- Case 3: Low-ID replay + concurrent in-range mutation right before publish ---
        // Finish page 4 (1501..2000), then on page 5 (2001) inject concurrent low-ID mutation right before publish!
        assertFalse(instanceB.runBoundedPendingIndexCheck(500).roundCompleted());
        PrivateMessageBatchStore.BoundedHealthCheckResult blockedPublish = instanceB.runBoundedPendingIndexCheck(500, null, () -> {
            // Concurrent low-ID replay/backfill at ID=50 right before publish!
            PrivateMessage lowFlush = new PrivateMessage();
            lowFlush.setId(50L); lowFlush.setSendId(10L); lowFlush.setRecvId(20L); lowFlush.setConvKey("10_20");
            instanceA.ackFlushedMessages(List.of(lowFlush));
            // Also simulate a low-ID broken record 60 replayed into dirty set
            redis.opsForZSet().remove(dir1020, "60");
            PrivateMessageBatchStore.markVerifyDirtyIfInRange(redis, 60L);
        });
        assertFalse(blockedPublish.roundCompleted(), "Concurrent low-ID change right before publish MUST block publish");
        assertFalse(blockedPublish.snapshotPublished());
        assertEquals("1", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE, "mainDone"),
                "Rejected publish must preserve mainDone=1 so next step only rechecks dirty IDs");
        // Next step re-checks dirty IDs {50, 60} and publishes snapshot reflecting dir gap 10:20 -> 60!
        PrivateMessageBatchStore.BoundedHealthCheckResult afterRecheck = instanceB.runBoundedPendingIndexCheck(500);
        assertTrue(afterRecheck.roundCompleted());
        assertTrue(afterRecheck.snapshotPublished());
        assertEquals("60", redis.opsForHash().get(RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS, "10:20"));
        assertEquals(5000L, readStore.computeSafeReadBound(30L, 40L, 5000L),
                "Known direction gap at 60 for 10:20 must NOT block unrelated 30:40");
    }

    @Test
    void p4fix5_04_p202_realLua_midRangeEqualCardinalitySwapMustClampReadAndSyncAndIsolateDirections() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, jdbc, null, null);
        ReadPositionStore readStore = new ReadPositionStore(redis, jdbc);

        // Seed 2001 complete items: 1..999 and 1001..2001 in 50:60, item 1000 in 10:20
        String dir5060 = PrivateMessageBatchStore.pendingDirKey(50L, 60L);
        String dir1020 = PrivateMessageBatchStore.pendingDirKey(10L, 20L);
        Map<String, String> metaBatch = new java.util.HashMap<>(2048);
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> allTuples = new HashSet<>(2048);
        Set<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>> dir5060Tuples = new HashSet<>(2048);
        for (int id = 1; id <= 2001; id++) {
            String s = Integer.toString(id);
            allTuples.add(org.springframework.data.redis.core.ZSetOperations.TypedTuple.of(s, (double) id));
            if (id == 1000) {
                metaBatch.put(s, "10:20:10_20|1000");
                redis.opsForZSet().add(dir1020, s, 1000.0);
            } else {
                metaBatch.put(s, "50:60:50_60|" + id);
                dir5060Tuples.add(org.springframework.data.redis.core.ZSetOperations.TypedTuple.of(s, (double) id));
            }
        }
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, allTuples);
        redis.opsForZSet().add(dir5060, dir5060Tuples);
        redis.opsForHash().putAll(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, metaBatch);

        for (int i = 0; i < 6; i++) {
            if (store.runBoundedPendingIndexCheck(500).roundCompleted()) {
                break;
            }
        }
        assertTrue(redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH) > 0);

        // --- Case 1: Record Redis Lua call count per 500-item page (must be 1 call/page, NOT 1800 serial round-trips!) ---
        PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount();
        assertEquals(1800L, readStore.computeSafeReadBound(30L, 40L, 1800L));
        long luaCallsFor1800 = PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount();
        assertEquals(4L, luaCallsFor1800,
                "Verifying 1800 pending items at 500/page must take exactly 4 batched Lua calls (1 per page), got " + luaCallsFor1800);

        // --- Case 2: Delete ONLY other direction's index (10:20 at 1000), keeping META 1000 intact ---
        redis.opsForZSet().remove(dir1020, "1000");
        // Affected direction 10:20 is strictly clamped to 999 and sync sees unindexed gap!
        assertEquals(999L, readStore.computeSafeReadBound(10L, 20L, 1800L));
        assertTrue(store.hasUnindexedLegacyPendingForConv(10L, 20L));
        // Unrelated direction 30:40 STILL advances to 1800, sync is NOT blocked, and global snapshot is NOT deleted!
        assertEquals(1800L, readStore.computeSafeReadBound(30L, 40L, 1800L));
        assertFalse(store.hasUnindexedLegacyPendingForConv(30L, 40L));
        assertTrue(redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH) > 0,
                "Another direction's known gap MUST NOT delete the global health snapshot");

        // --- Case 3: Exact P2-02 mid-range equal-cardinality swap (unknown ownership at 1000: delete META 1000, add META 9999) ---
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "1000");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "9999", "99:99:99_99|9999");
        assertEquals(2001L, redis.opsForHash().size(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META));

        PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount();
        long boundUnrelated = readStore.computeSafeReadBound(30L, 40L, 1800L);
        long callsToCatchMidRange = PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount();
        assertEquals(999L, boundUnrelated,
                "Unknown-ownership mid-range equal-cardinality swap at 1000 MUST clamp unrelated conv to 999");
        assertEquals(2L, callsToCatchMidRange, "Should stop early on page 2 (2 Lua calls) upon finding unknown gap 1000");
        assertEquals(999L, readStore.computeSafeReadBound(10L, 20L, 1800L));
        assertTrue(store.hasUnindexedLegacyPendingForConv(10L, 20L));
        assertTrue(store.hasUnindexedLegacyPendingForConv(30L, 40L));

        // --- Case 4: Repair 1000 -> full advancement & sync immediately recover! ---
        redis.opsForHash().delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "9999");
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, "1000", "10:20:10_20|1000");
        redis.opsForZSet().add(dir1020, "1000", 1000.0);
        for (int i = 0; i < 6; i++) {
            if (store.runBoundedPendingIndexCheck(500).roundCompleted()) {
                break;
            }
        }
        assertEquals(1800L, readStore.computeSafeReadBound(30L, 40L, 1800L));
        assertFalse(store.hasUnindexedLegacyPendingForConv(30L, 40L));

        // --- Case 5: Single-call budget exhausted (maxPages=2 -> 1000 items) clamps strictly to continuous verified boundary 1000 ---
        try {
            PrivateMessageBatchStore.setInlineVerifyMaxPages(2);
            PrivateMessageBatchStore.setGlobalPendingIndexHealthSnapshotTrusted(false);
            assertEquals(1000L, readStore.computeSafeReadBound(30L, 40L, 1800L),
                    "When per-read budget covers only 1..1000, safeBound MUST stop at continuous verified boundary 1000");
        } finally {
            PrivateMessageBatchStore.setInlineVerifyMaxPages(8);
            PrivateMessageBatchStore.setGlobalPendingIndexHealthSnapshotTrusted(true);
        }
    }

    @Test
    void scopedFlushLeavesOtherConversationsAndUsersInRedis() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, jdbc, redissonClient, null);
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "0");
        enqueue(store, 1, 2);
        enqueue(store, 2, 1);
        enqueue(store, 1, 3);
        enqueue(store, 3, 4);
        assertTrue(store.hasPendingForConv(2L, 1L));
        assertFalse(store.hasPendingForConv(7L, 8L));
        store.flushConversation(7L, 8L);
        org.mockito.Mockito.verifyNoInteractions(jdbc);
        store.flushConversation(1L, 2L);
        assertEquals(2, store.getPendingCount());
        assertNull(store.findPending(1L));
        assertNull(store.findPending(2L));
        assertNotNull(store.findPending(3L));
        store.flushOffline(1L, 3L);
        assertEquals(2, store.getPendingCount());
        store.flushOffline(1L, 0L);
        assertEquals(1, store.getPendingCount());
        assertNotNull(store.findPending(4L));
        store.flushOffline(4L, 0L);
        assertEquals(0, store.getPendingCount());
        for (int user = 1; user <= 4; user++) {
            assertFalse(redis.hasKey(RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":user:" + user));
        }
        assertFalse(redis.hasKey(RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":counts"));
    }

    private void enqueue(PrivateMessageBatchStore store, long from, long to) {
        PrivateMessage m = new PrivateMessage();
        m.setSendId(from);
        m.setRecvId(to);
        m.setConvKey(Math.min(from, to) + "_" + Math.max(from, to));
        m.setSendTime(new Date());
        m.setType(MessageType.TEXT.code());
        m.setStatus(MessageStatus.PENDING.code());
        String seq = "seq:" + m.getConvKey();
        store.enqueueNew(m, seq, "max:" + m.getConvKey(), 600, () -> redis.opsForValue().set(seq, "0"));
    }

    @Test
    void missingScopeIndexBlocksOnlyItsOwnerUntilBackgroundRepair() {
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, mock(JdbcTemplate.class), redissonClient, null);
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "0");
        enqueue(store, 1, 2);
        redis.delete(PrivateMessageBatchStore.pendingDirKey(1L, 2L));
        redis.delete(RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":user:2");
        store.flushConversation(3L, 4L);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.flushOffline(2L, 0));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> store.flushConversation(1L, 2L));
        assertTrue(store.runBoundedPendingIndexCheck(500).roundCompleted());
        assertEquals(1L, store.findMinPendingIdForDirection(1L, 2L));
        assertEquals(1L, store.flushOffline(2L, 0));
        assertEquals(0L, store.getPendingCount());
    }

    @Test
    void verifiedDirectionDoesNotScanUnrelated4001PendingItems() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PrivateMessageBatchStore store = new PrivateMessageBatchStore(redis, jdbc, redissonClient, null);
        ReadPositionStore positions = new ReadPositionStore(redis, jdbc);
        redis.opsForValue().set(RedisKey.IM_PRIVATE_MESSAGE_ID_COUNTER, "0");
        enqueue(store, 10, 20);
        String other = PrivateMessageBatchStore.pendingDirKey(30L, 40L);
        redis.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<>("""
                for i=2,4002 do
                  redis.call('ZADD', KEYS[1], i, i)
                  redis.call('HSET', KEYS[2], i, '30:40:30_40|' .. i)
                  redis.call('ZADD', KEYS[3], i, i)
                end
                redis.call('HSET', KEYS[4], 'total', 4002, KEYS[3], 4001)
                return 1
                """, Long.class), List.of(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                RedisKey.IM_PRIVATE_MESSAGE_PENDING_META, other, RedisKey.IM_PRIVATE_MESSAGE_PENDING_DIR + ":counts"));
        PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount();
        assertEquals(5000, positions.computeSafeReadBound(7, 8, 5000));
        assertEquals(0, positions.computeSafeReadBound(10, 20, 5000));
        assertFalse(store.hasUnindexedLegacyPendingForConv(7L, 8L));
        assertEquals(0, PrivateMessageBatchStore.getAndResetVerifyRangeLuaCallCount());
        redis.opsForZSet().remove(PrivateMessageBatchStore.pendingDirKey(10L, 20L), "1");
        assertEquals(0, positions.computeSafeReadBound(10, 20, 5000));
    }

    @Test
    void firstSendChecksPendingStatusDuringLeaseRenewal() {
        PrivateDeliveryCompensationService worker = new PrivateDeliveryCompensationService(redis, mock(IMClient.class),
                (MessageObservabilityMetrics) null, 3, 15000L, 10);
        worker.setClock(() -> 1000L);
        worker.setRecalledChecker(id -> { throw new AssertionError("unexpected fallback"); });
        seedDeliveryTask(71, 2000);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_DELIVERY_LEASE, "71", "tok|2000|owner");
        PrivateMessage message = new PrivateMessage();
        message.setStatus(MessageStatus.PENDING.code());
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "71", JSON.toJSONString(message));
        assertTrue(worker.verifyAndRenewLeaseBeforeSend(71L, "tok"));
        message.setStatus(MessageStatus.RECALL.code());
        redis.opsForHash().put(RedisKey.IM_PRIVATE_MESSAGE_PENDING, "71", JSON.toJSONString(message));
        assertFalse(worker.verifyAndRenewLeaseBeforeSend(71L, "tok"));
        assertFalse(redis.opsForHash().hasKey(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, "71"));
    }

    private void seedDeliveryTask(long id, long nextDueMs) {
        PrivateMessageVO vo = new PrivateMessageVO();
        vo.setId(id);
        vo.setSeqNo(id);
        vo.setSendId(101L);
        vo.setRecvId(202L);
        vo.setContent("body-" + id);
        PrivateDeliveryCompensationService.PendingPrivateDeliveryTask task =
                new PrivateDeliveryCompensationService.PendingPrivateDeliveryTask(
                        id, id, "101_202", "p:101_202",
                        new IMUserInfo(101L, 0), 202L, IMTerminalType.validCodes(), true, true, vo,
                        "idemp-" + id, null, null, 0, 500L);
        redis.opsForHash().put(RedisKey.IM_PRIVATE_DELIVERY_PAYLOAD, Long.toString(id), JSON.toJSONString(task));
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_DELIVERY_ZSET, Long.toString(id), nextDueMs);
        redis.opsForZSet().add(RedisKey.IM_PRIVATE_DELIVERY_CREATED, Long.toString(id), 500.0);
    }

    private DeliveryAckTracker newAckTracker(IMClient imClient,
                                             PrivateMessageBatchStore batchStore,
                                             PrivateMessageMapper mapper,
                                             OfflinePushService offlinePush) {
        DeliveryAckProperties props = new DeliveryAckProperties();
        props.setEnabled(true);
        props.setTimeoutSeconds(15);
        props.setMaxRetries(2);
        DeliveryAckTracker tracker = new DeliveryAckTracker(props, redis, batchStore, mapper, offlinePush);
        tracker.setImClient(imClient);
        return tracker;
    }

    private IMDeliveryAck ack(Long userId, Integer terminal, List<Long> ids, String connGen) {
        IMDeliveryAck a = new IMDeliveryAck();
        a.setUserId(userId);
        a.setTerminal(terminal);
        a.setIds(ids);
        a.setConnGen(connGen);
        return a;
    }

    private static String resolveRedisServerExecutable() {
        String[] candidates = {"redis-server", "redis-server.exe"};
        for (String candidate : candidates) {
            try {
                Process p = new ProcessBuilder(candidate, "--version").start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
