package com.bx.implatform.service.impl;

import com.bx.imclient.listener.MessageListenerMulticaster;
import com.bx.imclient.sender.IMSender;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.mq.RedisMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PrivateDispatchConcurrencyTest {
    @Test
    void timeoutKeepsOnlyUnconfirmedTargetsForCompensation() {
        MQPublisher publisher = mock(MQPublisher.class);
        when(publisher.getSendTimeoutMs()).thenReturn(0L);
        RedisMQTemplate routes = mock(RedisMQTemplate.class, RETURNS_DEEP_STUBS);
        when(routes.opsForValue().multiGet(anyList())).thenReturn(List.of(1, 2));
        IMSender sender = new IMSender(publisher, mock(MessageListenerMulticaster.class));
        ReflectionTestUtils.setField(sender, "redisMQTemplate", routes);
        CompletableFuture<Void> late = new CompletableFuture<>();
        when(publisher.sendAsync(anyString(), eq("p:1_2"), any()))
                .thenReturn(late).thenReturn(CompletableFuture.completedFuture(null));
        IMUserInfo web = new IMUserInfo(2L, 0);
        IMUserInfo app = new IMUserInfo(2L, 1);
        var report = sender.sendPrivateTargetsWithReport(new IMUserInfo(1L, 0), List.of(web, app),
                List.of(), true, "body", "p:1_2");
        late.complete(null);
        assertEquals(List.of(app), report.getSucceededReceivers());
        assertEquals(List.of(web), report.getFailedReceivers());
    }

    @Test
    void laterSubmissionCanCompleteEarlierPublishAndOnlyFailuresAreRetried() {
        MQPublisher publisher = mock(MQPublisher.class);
        when(publisher.getSendTimeoutMs()).thenReturn(1000L);
        RedisMQTemplate routes = mock(RedisMQTemplate.class, RETURNS_DEEP_STUBS);
        when(routes.opsForValue().multiGet(anyList())).thenReturn(List.of(1, 2, 1));
        IMSender sender = new IMSender(publisher, mock(MessageListenerMulticaster.class));
        ReflectionTestUtils.setField(sender, "redisMQTemplate", routes);
        CompletableFuture<Void> first = new CompletableFuture<>();
        when(publisher.sendAsync(anyString(), eq("p:1_2"), any()))
                .thenReturn(first)
                .thenThrow(new IllegalStateException("submit failed"))
                .thenAnswer(call -> {
                    first.complete(null);
                    return CompletableFuture.failedFuture(new IllegalStateException("broker failed"));
                });
        IMUserInfo web = new IMUserInfo(2L, 0);
        IMUserInfo app = new IMUserInfo(2L, 1);
        IMUserInfo self = new IMUserInfo(1L, 1);
        var report = sender.sendPrivateTargetsWithReport(new IMUserInfo(1L, 0), List.of(web, app),
                List.of(self), true, "body", "p:1_2");
        assertEquals(List.of(web), report.getSucceededReceivers());
        assertEquals(List.of(app), report.getFailedReceivers());
        assertEquals(List.of(self), report.getFailedSelfTargets());
    }
}
