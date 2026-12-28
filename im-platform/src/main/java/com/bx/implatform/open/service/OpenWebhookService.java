package com.bx.implatform.open.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.bx.implatform.open.config.OpenPlatformProperties;
import com.bx.implatform.open.entity.OpenOAuthClient;
import com.bx.implatform.open.entity.OpenOAuthToken;
import com.bx.implatform.open.entity.OpenWebhookOutbox;
import com.bx.implatform.mapper.OpenWebhookOutboxMapper;
import com.bx.implatform.open.mapper.OpenOAuthClientMapper;
import com.bx.implatform.open.mapper.OpenOAuthTokenMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Transactional Outbox + async afterCommit delivery + multi-instance CAS claiming
 * for HMAC-SHA256 signed webhooks from box-im to Personal Agent.
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "open-platform.enabled", havingValue = "true")
public class OpenWebhookService {

    private static final String SCOPE_EVENTS = "rent:events.subscribe";
    private static final long BASE_BACKOFF_MS = 30_000L;

    private final OpenOAuthTokenMapper tokenMapper;
    private final OpenOAuthClientMapper clientMapper;
    private final OpenWebhookOutboxMapper outboxMapper;
    private final OpenPlatformProperties properties;
    private final HttpClient httpClient;
    private final Executor deliveryExecutor;
    private final boolean ownsExecutor;

    @Autowired
    public OpenWebhookService(OpenOAuthTokenMapper tokenMapper,
                              OpenOAuthClientMapper clientMapper,
                              OpenWebhookOutboxMapper outboxMapper,
                              OpenPlatformProperties properties) {
        this(tokenMapper, clientMapper, outboxMapper, properties,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
                createDefaultExecutor(properties), true);
    }

    OpenWebhookService(OpenOAuthTokenMapper tokenMapper,
                       OpenOAuthClientMapper clientMapper,
                       OpenWebhookOutboxMapper outboxMapper,
                       OpenPlatformProperties properties,
                       HttpClient httpClient,
                       Executor deliveryExecutor) {
        this(tokenMapper, clientMapper, outboxMapper, properties, httpClient, deliveryExecutor, false);
    }

    private OpenWebhookService(OpenOAuthTokenMapper tokenMapper,
                               OpenOAuthClientMapper clientMapper,
                               OpenWebhookOutboxMapper outboxMapper,
                               OpenPlatformProperties properties,
                               HttpClient httpClient,
                               Executor deliveryExecutor,
                               boolean ownsExecutor) {
        this.tokenMapper = tokenMapper;
        this.clientMapper = clientMapper;
        this.outboxMapper = outboxMapper;
        this.properties = properties;
        this.httpClient = httpClient;
        this.deliveryExecutor = deliveryExecutor;
        this.ownsExecutor = ownsExecutor;
    }

    private static ExecutorService createDefaultExecutor(OpenPlatformProperties props) {
        int maxThreads = Math.max(1, props.getWebhookPoolSize());
        int coreThreads = Math.min(2, maxThreads);
        int queueCap = Math.max(16, props.getWebhookQueueCapacity());
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "open-webhook-delivery-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        return new ThreadPoolExecutor(coreThreads, maxThreads, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCap), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        if (ownsExecutor && deliveryExecutor instanceof ExecutorService exec) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Enqueues signed webhook events for all active authorized clients of {@code tenantUserId}
     * that hold the {@code rent:events.subscribe} scope.
     * <p>
     * When called inside an active Spring transaction, outbox rows commit atomically with the
     * business write and the first HTTP delivery is dispatched asynchronously via {@code afterCommit}
     * so downstream HTTP timeouts never block or roll back the business request.
     */
    public void publishTenantEvent(Long tenantUserId, String eventType, Map<String, Object> data) {
        if (tenantUserId == null || StrUtil.isBlank(eventType)) {
            return;
        }
        List<OpenWebhookOutbox> enqueued = enqueueOutboxRows(tenantUserId, eventType, data);
        if (enqueued.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatchBatchAsync(enqueued);
                }
            });
        } else {
            dispatchBatchAsync(enqueued);
        }
    }

    private List<OpenWebhookOutbox> enqueueOutboxRows(Long tenantUserId, String eventType, Map<String, Object> data) {
        List<OpenOAuthToken> tokens = tokenMapper.selectList(
            new LambdaQueryWrapper<OpenOAuthToken>()
                .eq(OpenOAuthToken::getUserId, tenantUserId)
                .eq(OpenOAuthToken::getRevoked, false)
                .gt(OpenOAuthToken::getRefreshExpiresAt, new Date())
        );
        Set<String> targetClients = new LinkedHashSet<>();
        for (OpenOAuthToken t : tokens) {
            if (StrUtil.nullToEmpty(t.getScopes()).contains(SCOPE_EVENTS)) {
                targetClients.add(t.getClientId());
            }
        }
        if (targetClients.isEmpty()) {
            return List.of();
        }
        List<OpenWebhookOutbox> enqueued = new ArrayList<>(targetClients.size());
        for (String clientId : targetClients) {
            OpenOAuthClient client = clientMapper.selectOne(
                new LambdaQueryWrapper<OpenOAuthClient>()
                    .eq(OpenOAuthClient::getClientId, clientId)
                    .eq(OpenOAuthClient::getStatus, 1)
            );
            if (client == null || StrUtil.isBlank(client.getWebhookUrl())) {
                continue;
            }
            String eventId = "bxevt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("event_id", eventId);
            body.put("event_type", eventType);
            body.put("external_user_id", "boxim_u_" + tenantUserId);
            body.put("data", data == null ? Map.of() : data);

            Date now = new Date();
            OpenWebhookOutbox outbox = new OpenWebhookOutbox();
            outbox.setEventId(eventId);
            outbox.setClientId(clientId);
            outbox.setConvKey("");
            outbox.setUserId(tenantUserId);
            outbox.setEventType(eventType);
            outbox.setPayloadJson(JSON.toJSONString(body));
            outbox.setStatus(OpenWebhookOutbox.STATUS_PENDING);
            outbox.setRetryCount(0);
            outbox.setNextRetryAt(now);
            outbox.setClaimToken("");
            outbox.setLeaseUntil(null);
            outbox.setLastError("");
            outbox.setCreatedTime(now);
            outbox.setUpdatedTime(now);
            outboxMapper.insert(outbox);
            enqueued.add(outbox);
        }
        return enqueued;
    }

    private void dispatchBatchAsync(List<OpenWebhookOutbox> rows) {
        for (OpenWebhookOutbox row : rows) {
            try {
                deliveryExecutor.execute(() -> claimAndDeliver(row));
            } catch (RejectedExecutionException e) {
                // Outbox row is already committed; the scheduled poller will deliver it cleanly.
                log.warn("Webhook delivery queue full, deferring event {} to scheduled poller", row.getEventId());
            }
        }
    }

    @Scheduled(fixedDelay = 30_000)
    public void retryPendingOutbox() {
        Date now = new Date();
        int reclaimed = outboxMapper.reclaimExpired(now);
        if (reclaimed > 0) {
            log.warn("Reclaimed {} expired processing open_webhook_outbox rows", reclaimed);
        }
        List<OpenWebhookOutbox> pending = outboxMapper.selectList(
            new LambdaQueryWrapper<OpenWebhookOutbox>()
                .eq(OpenWebhookOutbox::getStatus, OpenWebhookOutbox.STATUS_PENDING)
                .le(OpenWebhookOutbox::getNextRetryAt, now)
                // P4-06 隔离内部 IM 事件（client_id 以 internal: 开头），防止外部 Webhook 轮询误抢并 markDead
                .notLikeRight(OpenWebhookOutbox::getClientId, "internal:")
                .orderByAsc(OpenWebhookOutbox::getId)
                .last("LIMIT 50")
        );
        for (OpenWebhookOutbox row : pending) {
            claimAndDeliver(row);
        }
    }

    boolean claimAndDeliver(OpenWebhookOutbox row) {
        if (row == null || row.getId() == null) {
            return false;
        }
        Date now = new Date();
        long leaseMs = Math.max(10, properties.getWebhookLeaseSeconds()) * 1000L;
        Date leaseUntil = new Date(now.getTime() + leaseMs);
        String claimToken = UUID.randomUUID().toString().replace("-", "");
        if (outboxMapper.claim(row.getId(), claimToken, now, leaseUntil) == 0) {
            return false;
        }
        OpenOAuthClient client = clientMapper.selectOne(
            new LambdaQueryWrapper<OpenOAuthClient>()
                .eq(OpenOAuthClient::getClientId, row.getClientId())
                .eq(OpenOAuthClient::getStatus, 1)
        );
        if (client == null || StrUtil.isBlank(client.getWebhookUrl())) {
            int retries = row.getRetryCount() == null ? 0 : row.getRetryCount();
            outboxMapper.markDead(row.getId(), claimToken, retries, "Client disabled or webhook_url empty", new Date());
            return true;
        }
        deliverClaimed(row, client, claimToken);
        return true;
    }

    private void deliverClaimed(OpenWebhookOutbox row, OpenOAuthClient client, String claimToken) {
        String timestamp = String.valueOf(System.currentTimeMillis() / 1000L);
        byte[] rawBody = row.getPayloadJson().getBytes(StandardCharsets.UTF_8);
        String signature = signHmacSha256(StrUtil.nullToEmpty(client.getWebhookSecret()), timestamp, rawBody);

        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(client.getWebhookUrl()))
                .timeout(Duration.ofMillis(properties.getWebhookTimeoutMs()))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("X-BoxIM-Event-Id", row.getEventId())
                .header("X-BoxIM-Timestamp", timestamp)
                .header("X-BoxIM-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                outboxMapper.markSent(row.getId(), claimToken, new Date());
            } else {
                finalizeFailure(row, claimToken, "HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            finalizeFailure(row, claimToken, e.getMessage());
        }
    }

    private void finalizeFailure(OpenWebhookOutbox row, String claimToken, String err) {
        int nextRetry = (row.getRetryCount() == null ? 0 : row.getRetryCount()) + 1;
        String truncatedErr = StrUtil.sub(StrUtil.nullToEmpty(err), 0, 500);
        Date now = new Date();
        if (nextRetry >= properties.getWebhookMaxRetries()) {
            outboxMapper.markDead(row.getId(), claimToken, nextRetry, truncatedErr, now);
        } else {
            long backoffMs = (1L << Math.min(nextRetry - 1, 6)) * BASE_BACKOFF_MS;
            Date nextRetryAt = new Date(now.getTime() + backoffMs);
            outboxMapper.markRetry(row.getId(), claimToken, nextRetry, nextRetryAt, truncatedErr, now);
        }
    }

    public static String signHmacSha256(String secret, String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            byte[] sig = mac.doFinal(rawBody);
            StringBuilder sb = new StringBuilder(sig.length * 2);
            for (byte b : sig) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
