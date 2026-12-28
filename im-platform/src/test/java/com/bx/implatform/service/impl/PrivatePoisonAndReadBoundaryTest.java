package com.bx.implatform.service.impl;

import com.alibaba.fastjson.JSON;
import com.bx.implatform.contant.RedisKey;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.enums.MessageStatus;
import com.bx.implatform.enums.MessageType;
import com.bx.implatform.metrics.MessageObservabilityMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PrivatePoisonAndReadBoundaryTest {

    @Mock
    private StringRedisTemplate stringRedis;
    @Mock
    private JdbcTemplate jdbc;
    @Mock
    private RedissonClient redisson;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private HashOperations<String, Object, Object> hashOps;
    @Mock
    private ZSetOperations<String, String> zSetOps;
    @Mock
    private SetOperations<String, String> setOps;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private RLock lock;

    private SimpleMeterRegistry registry;
    private MessageObservabilityMetrics metrics;
    private PrivateMessageBatchStore batchStore;
    private ReadPositionStore readPositionStore;

    @BeforeEach
    void setUp() {
        lenient().when(stringRedis.opsForHash()).thenReturn(hashOps);
        lenient().when(stringRedis.opsForZSet()).thenReturn(zSetOps);
        lenient().when(stringRedis.opsForSet()).thenReturn(setOps);
        lenient().when(stringRedis.opsForValue()).thenReturn(valueOps);
        registry = new SimpleMeterRegistry();
        metrics = new MessageObservabilityMetrics(registry, 10_000L, 50, 10_000L);
        batchStore = new PrivateMessageBatchStore(stringRedis, jdbc, redisson, redisTemplate);
        batchStore.setObservabilityMetrics(metrics);
        readPositionStore = new ReadPositionStore(stringRedis, jdbc);
        readPositionStore.setRedisson(redisson);
    }

    @Test
    void dtoRejectsOversizedLocalIdOver32Chars() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        PrivateMessageDTO dto = new PrivateMessageDTO();
        dto.setLocalId("123456789012345678901234567890123"); // 33 chars
        dto.setRecvId(202L);
        dto.setContent("hi");
        dto.setType(MessageType.TEXT.code());

        Set<ConstraintViolation<PrivateMessageDTO>> violations = validator.validate(dto);
        assertFalse(violations.isEmpty());
        assertTrue(violations.stream().anyMatch(v -> v.getPropertyPath().toString().equals("localId")));

        dto.setLocalId("12345678901234567890123456789012"); // 32 chars
        assertTrue(validator.validate(dto).isEmpty());
    }

    @Test
    void poisonMessageIsolatedToDlqWhileHealthyConversationPersistsAndAcks() {
        when(redisson.getLock(RedisKey.IM_LOCK_PRIVATE_MESSAGE_BATCH)).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);

        PrivateMessage poison = msg(50L, "oversized_local_id_xxxxxxxxxxxxxxxxxxxxxxxxx", 1L, 2L);
        PrivateMessage healthy = msg(51L, "ok-local-51", 3L, 4L);

        Set<String> pendingIds = new LinkedHashSet<>(List.of("50", "51"));
        when(zSetOps.range(RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS, 0, 499))
                .thenReturn(pendingIds)
                .thenReturn(Set.of());
        when(hashOps.multiGet(eq(RedisKey.IM_PRIVATE_MESSAGE_PENDING), anyList()))
                .thenReturn(List.of(JSON.toJSONString(poison), JSON.toJSONString(healthy)));
        when(valueOps.multiGet(anyList())).thenReturn(List.of("", ""));

        // Batch containing msg 50 fails with deterministic DataIntegrityViolationException; healthy msg 51 succeeds
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(inv -> {
            Object raw = inv.getRawArguments()[1];
            Object[] args = raw instanceof Object[] arr ? arr : new Object[]{raw};
            for (Object a : args) {
                if (Long.valueOf(50L).equals(a)) {
                    throw new DataIntegrityViolationException("Data too long for column local_id");
                }
            }
            return 1;
        });

        batchStore.flush();

        // P1-06 & P4-FIX3-04: Poison msg 50 atomically isolated to DLQ + dlqDir + dlqSeq + localId indexes in single Lua call
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        PrivateMessageBatchStore.pendingDirKey(1L, 2L),
                        PrivateMessageBatchStore.dlqDirKey(1L, 2L),
                        PrivateMessageBatchStore.dlqSeqKey("1_2"),
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ)),
                eq("50"), eq("50"), eq("50"), anyString(), anyString()
        );

        // Healthy msg 51 atomically ACKed with its direction pending index & localId index in single batched Lua call
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_IDS,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ)),
                eq("51"), eq("3_4:3:ok-local-51"), eq(PrivateMessageBatchStore.pendingDirKey(3L, 4L))
        );
        assertEquals(1.0, registry.find("im.private.poison.events").tag("outcome", "isolated").counter().count());
    }

    @Test
    void poisonInConvABlocksOnlyConvABeyondDlqIdWhileConvBFlushesReadPositionNormally() {
        when(redisson.getLock(RedisKey.IM_LOCK_PRIVATE_READED_FLUSH)).thenReturn(lock);
        when(lock.tryLock()).thenReturn(true);

        Set<String> dirtyPairs = new LinkedHashSet<>(List.of("1:2", "3:4"));
        when(setOps.distinctRandomMembers(RedisKey.IM_PRIVATE_READED_DIRTY_SET, 200L)).thenReturn(dirtyPairs);
        when(hashOps.multiGet(eq(RedisKey.IM_PRIVATE_READED_DIRTY), anyList()))
                .thenReturn(List.of("0:60", "0:80"));

        // Conv A (1:2) has poison msg id=50 in DLQ; Conv B (3:4) has no pending/DLQ
        when(zSetOps.range(PrivateMessageBatchStore.pendingDirKey(1L, 2L), 0, 0)).thenReturn(Set.of());
        when(zSetOps.range(PrivateMessageBatchStore.dlqDirKey(1L, 2L), 0, 0)).thenReturn(Set.of("50"));
        when(zSetOps.range(PrivateMessageBatchStore.pendingDirKey(3L, 4L), 0, 0)).thenReturn(Set.of());
        when(zSetOps.range(PrivateMessageBatchStore.dlqDirKey(3L, 4L), 0, 0)).thenReturn(Set.of());

        readPositionStore.flushPrivateReadPositions();

        // Conv A only flushes safe prefix 0..49 (never crosses poison 50!)
        verify(jdbc).update(
                anyString(),
                eq(MessageStatus.READED.code()), eq(1L), eq(2L), eq(0L), eq(49L), eq(MessageStatus.RECALL.code())
        );
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_READED_DIRTY, RedisKey.IM_PRIVATE_READED_DIRTY_SET)),
                eq("1:2"), eq("49")
        );

        // Conv B flushes full 0..80 completely unblocked!
        verify(jdbc).update(
                anyString(),
                eq(MessageStatus.READED.code()), eq(3L), eq(4L), eq(0L), eq(80L), eq(MessageStatus.RECALL.code())
        );
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(RedisKey.IM_PRIVATE_READED_DIRTY, RedisKey.IM_PRIVATE_READED_DIRTY_SET)),
                eq("3:4"), eq("80")
        );
    }

    @Test
    void replayDlqMessageOverlaysLatestReadStatusAndClearsDirectionBlock() {
        PrivateMessage poison = msg(50L, "oversized_local_id_xxxxxxxxxxxxxxxxxxxxxxxxx", 1L, 2L);
        PrivateMessageBatchStore.PoisonMessageRecord rec = new PrivateMessageBatchStore.PoisonMessageRecord(
                50L, poison, JSON.toJSONString(poison), "too long", System.currentTimeMillis(), 0);

        when(hashOps.get(RedisKey.IM_PRIVATE_MESSAGE_DLQ, "50")).thenReturn(JSON.toJSONString(rec));
        // Receiver already read up to 60 in Redis
        when(valueOps.multiGet(List.of(RedisKey.IM_PRIVATE_READED_POSITION + ":1:2"))).thenReturn(List.of("60"));

        boolean ok = batchStore.replayDlqMessage(50L, m -> {
            m.setLocalId("repaired-50");
            return m;
        });

        assertTrue(ok);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), argsCaptor.capture());
        Object[] args = argsCaptor.getValue();
        assertEquals("repaired-50", args[1]);
        // Status overlaid directly to READED (index 8 in insertBatch)
        assertEquals(MessageStatus.READED.code(), args[8]);
        // P1-06 & P4-FIX3-04: Atomic Lua cleanup clears DLQ, dlqDir, dlqSeq, pendingDir, pendingMeta, and localId indexes together
        verify(stringRedis).execute(
                any(RedisScript.class),
                eq(List.of(
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ,
                        PrivateMessageBatchStore.dlqDirKey(1L, 2L),
                        PrivateMessageBatchStore.dlqSeqKey("1_2"),
                        PrivateMessageBatchStore.pendingDirKey(1L, 2L),
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_META,
                        RedisKey.IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY,
                        RedisKey.IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ)),
                eq("50"), anyString()
        );
        assertEquals(1.0, registry.find("im.private.poison.events").tag("outcome", "replayed").counter().count());
    }

    @Test
    void flushPrivateReadPositionsSkipsWhenAnotherInstanceHoldsLock() {
        when(redisson.getLock(RedisKey.IM_LOCK_PRIVATE_READED_FLUSH)).thenReturn(lock);
        when(lock.tryLock()).thenReturn(false);

        readPositionStore.flushPrivateReadPositions();

        verify(setOps, never()).distinctRandomMembers(anyString(), any(Long.class));
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }

    private PrivateMessage msg(Long id, String localId, Long sendId, Long recvId) {
        PrivateMessage m = new PrivateMessage();
        m.setId(id);
        m.setLocalId(localId);
        m.setSeqNo(id);
        m.setSendId(sendId);
        m.setRecvId(recvId);
        m.setConvKey(Math.min(sendId, recvId) + "_" + Math.max(sendId, recvId));
        m.setContent("hello");
        m.setType(MessageType.TEXT.code());
        m.setStatus(MessageStatus.PENDING.code());
        m.setSendTime(new Date());
        return m;
    }
}
