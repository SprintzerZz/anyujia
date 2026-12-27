package com.bx.imserver.lifecycle;

import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.IMChannelGroup;
import com.bx.imserver.netty.IMServerGroup;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

/**
 * K8s 探针端点。im-server 没有 Web 容器,用 JDK 自带的 HttpServer 提供:
 * <ul>
 *     <li>/health/live:进程存活即返回 200,排空期间也保持 200,避免下线过程中被 kubelet 重启</li>
 *     <li>/health/ready:长连接服务已启动且未进入下线流程时返回 200,否则 503</li>
 * </ul>
 * 探针端口与长连接端口分开,关闭长连接监听后探针仍可访问。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "im.health", value = "enable", havingValue = "true", matchIfMissing = true)
public class HealthServer {

    private final IMServerGroup serverGroup;

    private final GracefulShutdown gracefulShutdown;

    private final ObjectProvider<ServerPrometheusMetrics> prometheusMetricsProvider;

    @Value("${im.health.port:8880}")
    private int port;

    private HttpServer server;

    @PostConstruct
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "im-health");
            thread.setDaemon(true);
            return thread;
        }));
        server.createContext("/health/live", exchange -> respond(exchange, true));
        server.createContext("/health/ready",
            exchange -> respond(exchange, serverGroup.isReady() && !gracefulShutdown.isDraining()));
        server.createContext("/health/stats", exchange -> {
            String json = String.format("{\"serverId\":%d,\"channels\":%d,\"ready\":%s,\"draining\":%s}",
                IMServerGroup.serverId, IMChannelGroup.size(), serverGroup.isReady(), gracefulShutdown.isDraining());
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.createContext("/metrics", exchange -> {
            ServerPrometheusMetrics metrics = prometheusMetricsProvider == null ? null : prometheusMetricsProvider.getIfAvailable();
            String payload = metrics == null ? "" : metrics.scrape();
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        log.info("探针服务启动,端口:{}", port);
    }

    @PreDestroy
    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, boolean up) throws IOException {
        byte[] body = (up ? "UP" : "DOWN").getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(up ? 200 : 503, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }
}
