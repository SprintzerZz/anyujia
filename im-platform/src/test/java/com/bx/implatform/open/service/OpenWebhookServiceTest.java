package com.bx.implatform.open.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.bx.implatform.open.config.OpenPlatformProperties;
import com.bx.implatform.open.entity.OpenOAuthClient;
import com.bx.implatform.open.entity.OpenOAuthToken;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.open.mapper.OpenOAuthClientMapper;
import com.bx.implatform.open.mapper.OpenOAuthTokenMapper;
import com.bx.implatform.open.mapper.OpenWebhookOutboxMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenWebhookServiceTest {

    @BeforeAll
    static void initMybatisPlus() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, OpenOAuthClient.class);
        TableInfoHelper.initTableInfo(assistant, OpenOAuthToken.class);
        TableInfoHelper.initTableInfo(assistant, OpenWebhookOutbox.class);
    }

    @AfterEach
    void cleanupSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishTenantEvent_defersAsyncHttpDeliveryUntilAfterCommitAndClaimsWithCas() throws Exception {
        OpenOAuthTokenMapper tokenMapper = mock(OpenOAuthTokenMapper.class);
        OpenOAuthClientMapper clientMapper = mock(OpenOAuthClientMapper.class);
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> okResp = mock(HttpResponse.class);
        when(okResp.statusCode()).thenReturn(200);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(okResp);

        OpenOAuthToken token = new OpenOAuthToken();
        token.setClientId("personal-agent-mobile");
        token.setScopes("rent:contract.read rent:events.subscribe");
        when(tokenMapper.selectList(any())).thenReturn(List.of(token));

        OpenOAuthClient client = new OpenOAuthClient();
        client.setClientId("personal-agent-mobile");
        client.setWebhookUrl("http://localhost:8000/api/v1/webhooks/boxim");
        client.setWebhookSecret("secret-1");
        client.setStatus(1);
        when(clientMapper.selectOne(any())).thenReturn(client);

        doAnswer(inv -> {
            OpenWebhookOutbox row = inv.getArgument(0);
            row.setId(42L);
            return 1;
        }).when(outboxMapper).insert(any(OpenWebhookOutbox.class));
        when(outboxMapper.claim(eq(42L), anyString(), any(Date.class), any(Date.class))).thenReturn(1);
        when(outboxMapper.markSent(eq(42L), anyString(), any(Date.class))).thenReturn(1);

        OpenPlatformProperties props = new OpenPlatformProperties();
        OpenWebhookService service = new OpenWebhookService(
                tokenMapper, clientMapper, outboxMapper, props, httpClient, Runnable::run);

        TransactionSynchronizationManager.initSynchronization();
        service.publishTenantEvent(101L, "CONTRACT_SIGNED", Map.of("contractId", 500L));

        // Before commit: outbox persisted inside tx, but zero HTTP calls fired yet
        verify(outboxMapper).insert(any(OpenWebhookOutbox.class));
        verify(httpClient, never()).send(any(HttpRequest.class), any());

        // Simulate transaction commit
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCommit();
        }

        ArgumentCaptor<String> claimTokenCaptor = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).claim(eq(42L), claimTokenCaptor.capture(), any(Date.class), any(Date.class));
        verify(httpClient).send(any(HttpRequest.class), any());
        verify(outboxMapper).markSent(eq(42L), eq(claimTokenCaptor.getValue()), any(Date.class));
    }

    @Test
    void claimAndDeliver_skipsHttpWhenAnotherInstanceAlreadyClaimedRow() throws Exception {
        OpenOAuthTokenMapper tokenMapper = mock(OpenOAuthTokenMapper.class);
        OpenOAuthClientMapper clientMapper = mock(OpenOAuthClientMapper.class);
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        HttpClient httpClient = mock(HttpClient.class);
        when(outboxMapper.claim(eq(99L), anyString(), any(Date.class), any(Date.class))).thenReturn(0);

        OpenWebhookOutbox row = new OpenWebhookOutbox();
        row.setId(99L);
        row.setClientId("personal-agent-mobile");
        row.setEventId("bxevt_001");
        row.setPayloadJson("{\"ok\":true}");

        OpenWebhookService service = new OpenWebhookService(
                tokenMapper, clientMapper, outboxMapper, new OpenPlatformProperties(), httpClient, Runnable::run);

        assertFalse(service.claimAndDeliver(row));
        verify(httpClient, never()).send(any(HttpRequest.class), any());
        verify(outboxMapper, never()).markSent(any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void retryPendingOutbox_reclaimsExpiredLeasesAndAppliesExponentialBackoffThenDeadLetters() throws Exception {
        OpenOAuthTokenMapper tokenMapper = mock(OpenOAuthTokenMapper.class);
        OpenOAuthClientMapper clientMapper = mock(OpenOAuthClientMapper.class);
        OpenWebhookOutboxMapper outboxMapper = mock(OpenWebhookOutboxMapper.class);
        HttpClient httpClient = mock(HttpClient.class);
        HttpResponse<String> errResp = mock(HttpResponse.class);
        when(errResp.statusCode()).thenReturn(503);
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(errResp);

        OpenOAuthClient client = new OpenOAuthClient();
        client.setClientId("personal-agent-mobile");
        client.setWebhookUrl("http://localhost:8000/api/v1/webhooks/boxim");
        client.setWebhookSecret("secret-1");
        client.setStatus(1);
        when(clientMapper.selectOne(any())).thenReturn(client);

        OpenWebhookOutbox retryRow = new OpenWebhookOutbox();
        retryRow.setId(10L);
        retryRow.setClientId("personal-agent-mobile");
        retryRow.setEventId("bxevt_retry");
        retryRow.setPayloadJson("{\"a\":1}");
        retryRow.setRetryCount(0);

        OpenWebhookOutbox finalRow = new OpenWebhookOutbox();
        finalRow.setId(11L);
        finalRow.setClientId("personal-agent-mobile");
        finalRow.setEventId("bxevt_dead");
        finalRow.setPayloadJson("{\"a\":2}");
        finalRow.setRetryCount(2);

        when(outboxMapper.reclaimExpired(any(Date.class))).thenReturn(1);
        when(outboxMapper.selectList(any())).thenReturn(List.of(retryRow, finalRow));
        when(outboxMapper.claim(eq(10L), anyString(), any(Date.class), any(Date.class))).thenReturn(1);
        when(outboxMapper.claim(eq(11L), anyString(), any(Date.class), any(Date.class))).thenReturn(1);

        OpenPlatformProperties props = new OpenPlatformProperties();
        props.setWebhookMaxRetries(3);
        OpenWebhookService service = new OpenWebhookService(
                tokenMapper, clientMapper, outboxMapper, props, httpClient, Runnable::run);

        service.retryPendingOutbox();

        verify(outboxMapper).reclaimExpired(any(Date.class));
        ArgumentCaptor<Date> nextRetryCaptor = ArgumentCaptor.forClass(Date.class);
        verify(outboxMapper).markRetry(eq(10L), anyString(), eq(1), nextRetryCaptor.capture(), eq("HTTP 503"), any(Date.class));
        assertTrue(nextRetryCaptor.getValue().getTime() > System.currentTimeMillis() + 20_000L);
        verify(outboxMapper).markDead(eq(11L), anyString(), eq(3), eq("HTTP 503"), any(Date.class));
        verify(outboxMapper, never()).markSent(any(), any(), any());
    }
}
