package com.bx.imserver.netty.push;

import com.bx.imserver.metrics.ServerPrometheusMetrics;
import io.netty.channel.Channel;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeKey;
import io.netty.util.concurrent.FastThreadLocal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * P3-07 同 Channel 连续写入合并 Flush 调度器（全程运行于 Channel 所属 EventLoop 单线程，无锁、零竞争）：
 * <ul>
 *     <li>达到 {@code flushCoalesceMaxFrames}（默认 16 帧）立即 flush；</li>
 *     <li>达到写高水位（{@code !channel.isWritable()}）立即 flush；</li>
 *     <li>否则将 Channel 记入该 EventLoop 的脏队列，由每个 EventLoop 至多 1 个的定时任务在
 *         {@code flushCoalesceDelayMs}（默认 1ms）内兜底统一 flush，避免为每个连接单独创建定时任务；</li>
 *     <li>心跳、控制帧直接 {@code writeAndFlush} 并清理挂起计数；关闭连接前调用 {@link #flushBeforeClose(Channel)} 立即刷出。</li>
 * </ul>
 */
@Slf4j
@Component
public class ChannelFlushCoalescer {

    static final AttributeKey<ChannelFlushState> FLUSH_STATE_ATTR =
            AttributeKey.valueOf("im_channel_flush_coalesce_state");

    private final GroupPushProperties properties;
    private final ServerPrometheusMetrics metrics;
    private final FastThreadLocal<EventLoopFlushState> loopStates = new FastThreadLocal<>() {
        @Override
        protected EventLoopFlushState initialValue() {
            return new EventLoopFlushState();
        }
    };

    @Autowired
    public ChannelFlushCoalescer(GroupPushProperties properties,
                                 ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(properties, metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public ChannelFlushCoalescer(GroupPushProperties properties, ServerPrometheusMetrics metrics) {
        this.properties = properties == null ? new GroupPushProperties() : properties;
        this.metrics = metrics;
    }

    /**
     * 在当前 Channel 对应的 EventLoop 线程中记录一次 {@code channel.write(...)}，并按阈值/高水位/1ms 定时器决定何时 flush。
     */
    public void markDirty(Channel channel) {
        if (channel == null) {
            return;
        }
        if (!properties.isFlushCoalesceEnabled()) {
            if (channel.isActive()) {
                channel.flush();
            }
            return;
        }
        if (!channel.isActive()) {
            clearPendingState(channel);
            return;
        }
        ChannelFlushState state = getOrCreateState(channel);
        state.pendingFrames++;
        int maxFrames = Math.max(1, properties.getFlushCoalesceMaxFrames());
        if (state.pendingFrames >= maxFrames) {
            state.pendingFrames = 0;
            channel.flush();
            recordFlush("max_frames");
            return;
        }
        if (!channel.isWritable()) {
            state.pendingFrames = 0;
            channel.flush();
            recordFlush("high_watermark");
            return;
        }
        EventLoopFlushState loopState = loopStates.get();
        if (!state.inDirtyQueue) {
            state.inDirtyQueue = true;
            loopState.dirtyChannels.addLast(channel);
        }
        if (!loopState.timerScheduled) {
            loopState.timerScheduled = true;
            long delayMs = Math.max(1L, properties.getFlushCoalesceDelayMs());
            EventLoop eventLoop = channel.eventLoop();
            try {
                eventLoop.schedule(() -> flushLoopDirtyChannels(loopState), delayMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                loopState.timerScheduled = false;
                flushLoopDirtyChannels(loopState);
            }
        }
    }

    /**
     * 当心跳/重连/强制下线等控制帧直接调用 {@code channel.writeAndFlush(...)} 时，
     * 清理可能残留的合并计数，避免 1ms 定时器再发一次多余空 flush。
     */
    public static void clearPendingState(Channel channel) {
        if (channel == null) {
            return;
        }
        ChannelFlushState state = channel.attr(FLUSH_STATE_ATTR).get();
        if (state != null) {
            state.pendingFrames = 0;
        }
    }

    /**
     * 关闭连接前确保已写入但尚未 flush 的数据帧立即刷出。
     */
    public static void flushBeforeClose(Channel channel) {
        if (channel == null) {
            return;
        }
        ChannelFlushState state = channel.attr(FLUSH_STATE_ATTR).get();
        if (state == null || state.pendingFrames <= 0) {
            return;
        }
        EventLoop eventLoop = channel.eventLoop();
        Runnable task = () -> {
            ChannelFlushState st = channel.attr(FLUSH_STATE_ATTR).get();
            if (st != null && st.pendingFrames > 0) {
                st.pendingFrames = 0;
                if (channel.isActive()) {
                    channel.flush();
                }
            }
        };
        if (eventLoop == null || eventLoop.inEventLoop()) {
            task.run();
        } else {
            try {
                eventLoop.execute(task);
            } catch (RejectedExecutionException ignored) {
                // EventLoop 正在关闭，跳过
            }
        }
    }

    private void flushLoopDirtyChannels(EventLoopFlushState loopState) {
        loopState.timerScheduled = false;
        int count = loopState.dirtyChannels.size();
        for (int i = 0; i < count; i++) {
            Channel ch = loopState.dirtyChannels.pollFirst();
            if (ch == null) {
                break;
            }
            ChannelFlushState st = ch.attr(FLUSH_STATE_ATTR).get();
            if (st == null) {
                continue;
            }
            st.inDirtyQueue = false;
            if (st.pendingFrames <= 0) {
                continue;
            }
            st.pendingFrames = 0;
            if (ch.isActive()) {
                ch.flush();
                recordFlush("timer");
            }
        }
    }

    private ChannelFlushState getOrCreateState(Channel channel) {
        ChannelFlushState state = channel.attr(FLUSH_STATE_ATTR).get();
        if (state == null) {
            state = new ChannelFlushState();
            channel.attr(FLUSH_STATE_ATTR).set(state);
        }
        return state;
    }

    private void recordFlush(String reason) {
        if (metrics != null) {
            metrics.recordFlushCoalesced(reason);
        }
    }

    static final class ChannelFlushState {
        int pendingFrames;
        boolean inDirtyQueue;
    }

    static final class EventLoopFlushState {
        final ArrayDeque<Channel> dirtyChannels = new ArrayDeque<>(64);
        boolean timerScheduled;
    }
}
