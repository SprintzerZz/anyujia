package com.bx.imserver.lifecycle;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMReconnectInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.IMChannelGroup;
import com.bx.imserver.netty.IMServer;
import com.bx.imserver.netty.push.ChannelFlushCoalescer;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 长连接节点的优雅下线。
 * <p>
 * 处于最后一个 phase,收到 SIGTERM 后最先停止,此时 Kafka 消费者(MQConsumerStarter)、MQPublisher、Redis 都还在工作:
 * 排空期间仍连在本节点的用户照常收消息,连接断开时的下线事件也能投递出去。
 * <ol>
 *     <li>就绪探针置为失败,负载均衡不再把新连接分到本节点</li>
 *     <li>关闭监听端口,不再接受新连接</li>
 *     <li>给已登录的连接推送重连通知,客户端在时间窗口内随机断开重连到其他节点</li>
 *     <li>等待客户端自行断开,超时后分批强制断开剩余连接</li>
 * </ol>
 * 之后 Spring 依次停止 Kafka 消费者、销毁 Bean(Netty 线程组、投递线程)。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GracefulShutdown implements SmartLifecycle {

    private static final long POLL_INTERVAL_MS = 200;

    private static final long FINAL_CLOSE_WAIT_MS = 5000;

    private final List<IMServer> imServers;

    private final GracefulShutdownProperties props;

    private volatile boolean running;

    private volatile boolean draining;

    public boolean isDraining() {
        return draining;
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        draining = true;
        long begin = System.currentTimeMillis();
        log.info("开始优雅下线,当前连接数:{}", IMChannelGroup.size());
        sleep(props.getUnreadyWaitMs());
        imServers.forEach(IMServer::stopAccept);
        int notified = notifyReconnect();
        log.info("已停止接受新连接,已通知{}个客户端重连", notified);
        awaitDisconnect();
        forceCloseRemaining();
        log.info("优雅下线完成,耗时{}ms,剩余连接数:{}", System.currentTimeMillis() - begin, IMChannelGroup.size());
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    private int notifyReconnect() {
        IMSendInfo<IMReconnectInfo> sendInfo = new IMSendInfo<>();
        sendInfo.setCmd(IMCmdType.RECONNECT.code());
        sendInfo.setData(new IMReconnectInfo(props.getReconnectWindowMs()));
        EncodedSendInfo encoded = EncodedSendInfo.of(sendInfo);
        AttributeKey<Long> userIdAttr = AttributeKey.valueOf(ChannelAttrKey.USER_ID);
        int notified = 0;
        for (Channel channel : IMChannelGroup.snapshot()) {
            if (channel.attr(userIdAttr).get() == null) {
                // 未登录(含 WebSocket 握手未完成)的连接无法接收协议消息,直接断开,客户端会自行重连
                ChannelFlushCoalescer.flushBeforeClose(channel);
                channel.close();
            } else {
                ChannelFlushCoalescer.clearPendingState(channel);
                channel.writeAndFlush(encoded);
                notified++;
            }
        }
        return notified;
    }

    private void awaitDisconnect() {
        long deadline = System.currentTimeMillis() + props.getAwaitMs();
        while (IMChannelGroup.size() > 0 && System.currentTimeMillis() < deadline) {
            sleep(POLL_INTERVAL_MS);
        }
    }

    private void forceCloseRemaining() {
        List<Channel> remaining = IMChannelGroup.snapshot();
        if (remaining.isEmpty()) {
            return;
        }
        // 不支持重连通知的旧客户端会走到这里,分批断开避免它们同一时刻涌向其他节点
        log.info("强制断开剩余连接:{}", remaining.size());
        int batchSize = Math.max(1, props.getCloseBatchSize());
        for (int i = 0; i < remaining.size(); i += batchSize) {
            remaining.subList(i, Math.min(i + batchSize, remaining.size())).forEach(ch -> {
                ChannelFlushCoalescer.flushBeforeClose(ch);
                ch.close();
            });
            if (i + batchSize < remaining.size()) {
                sleep(props.getCloseBatchIntervalMs());
            }
        }
        long deadline = System.currentTimeMillis() + FINAL_CLOSE_WAIT_MS;
        while (IMChannelGroup.size() > 0 && System.currentTimeMillis() < deadline) {
            sleep(POLL_INTERVAL_MS);
        }
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
