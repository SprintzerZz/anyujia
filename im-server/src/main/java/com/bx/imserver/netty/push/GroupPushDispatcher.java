package com.bx.imserver.netty.push;

import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P3-06 EventLoop 分组批量写入调度器：
 * <ul>
 *     <li>将单条群消息的 N 个接收连接按所属 {@link EventLoop} 合并分组，避免 N 次跨线程任务提交；</li>
 *     <li>每个 EventLoop 维护独立的 FIFO 有界队列，按 {@code eventLoopChunkSize} 分段写入，
 *         确保既不饿死读事件/心跳，又绝不让后到消息越过未完成的旧消息；</li>
 *     <li>写入前在 EventLoop 线程内复查通道活跃状态与 {@link UserChannelCtxMap} 绑定有效性，
 *         并在执行器拒绝、队列满载或写入异常时释放预算与引用。</li>
 * </ul>
 */
@Slf4j
@Component
public class GroupPushDispatcher {

    public record ChannelTarget(IMUserInfo receiver, ChannelHandlerContext ctx) {
    }

    public interface PushCallback {
        void onWriteSuccess(IMUserInfo receiver);

        void onNotFindChannel(IMUserInfo receiver);

        void onWriteFailure(IMUserInfo receiver, Throwable cause);
    }

    private final GroupPushProperties properties;
    private final ChannelFlushCoalescer flushCoalescer;
    private final PushFailureLogAggregator failureLogAggregator;
    private final SlowChannelBackpressureManager backpressureManager;
    private final ServerPrometheusMetrics metrics;
    private final ConcurrentHashMap<EventLoop, LoopPushQueue> loopQueues = new ConcurrentHashMap<>();
    private final AtomicLong totalQueuedTargets = new AtomicLong();
    private final AtomicLong totalQueuedBytes = new AtomicLong();

    @Autowired
    public GroupPushDispatcher(GroupPushProperties properties,
                               ChannelFlushCoalescer flushCoalescer,
                               PushFailureLogAggregator failureLogAggregator,
                               ObjectProvider<SlowChannelBackpressureManager> backpressureProvider,
                               ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(properties, flushCoalescer, failureLogAggregator,
                backpressureProvider == null ? null : backpressureProvider.getIfAvailable(),
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public GroupPushDispatcher(GroupPushProperties properties,
                               ChannelFlushCoalescer flushCoalescer,
                               PushFailureLogAggregator failureLogAggregator,
                               ServerPrometheusMetrics metrics) {
        this(properties, flushCoalescer, failureLogAggregator, null, metrics);
    }

    public GroupPushDispatcher(GroupPushProperties properties,
                               ChannelFlushCoalescer flushCoalescer,
                               PushFailureLogAggregator failureLogAggregator,
                               SlowChannelBackpressureManager backpressureManager,
                               ServerPrometheusMetrics metrics) {
        this.properties = properties == null ? new GroupPushProperties() : properties;
        this.flushCoalescer = flushCoalescer == null ? new ChannelFlushCoalescer(this.properties, metrics) : flushCoalescer;
        this.failureLogAggregator = failureLogAggregator == null
                ? new PushFailureLogAggregator(this.properties, metrics) : failureLogAggregator;
        this.backpressureManager = backpressureManager;
        this.metrics = metrics;
        if (this.metrics != null) {
            this.metrics.registerPushQueueGauge(
                    "im.server.push.queue.targets",
                    "Current queued target writes across Netty EventLoops",
                    totalQueuedTargets,
                    AtomicLong::get);
            this.metrics.registerPushQueueGauge(
                    "im.server.push.queue.bytes",
                    "Estimated queued outbound bytes across Netty EventLoops",
                    totalQueuedBytes,
                    AtomicLong::get);
        }
    }

    public long getTotalQueuedTargets() {
        return totalQueuedTargets.get();
    }

    public long getTotalQueuedBytes() {
        return totalQueuedBytes.get();
    }

    /** 返回所有 EventLoop 中最高的队列占用率（目标数与字节数取较大者），供网关过载状态机使用 */
    public double getMaxLoopOccupancyRatio() {
        int maxTargets = Math.max(1, properties.getMaxPendingTargetsPerLoop());
        long maxBytes = Math.max(1024L, properties.getMaxPendingBytesPerLoop());
        double maxRatio = 0.0;
        for (LoopPushQueue lq : loopQueues.values()) {
            double tr = (double) lq.queuedTargets.get() / maxTargets;
            double br = (double) lq.queuedBytes.get() / maxBytes;
            maxRatio = Math.max(maxRatio, Math.max(tr, br));
        }
        return Math.min(1.0, maxRatio);
    }

    /** 返回当前待写队列中最老批次的排队等待时长（毫秒），供网关过载状态机使用 */
    public long getOldestQueueWaitMs() {
        long now = System.nanoTime();
        long maxWaitNs = 0L;
        for (LoopPushQueue lq : loopQueues.values()) {
            DispatchBatch head = lq.queue.peek();
            if (head != null) {
                long waitNs = now - head.enqueueNanos;
                if (waitNs > maxWaitNs) {
                    maxWaitNs = waitNs;
                }
            }
        }
        return maxWaitNs / 1_000_000L;
    }

    /**
     * 按 EventLoop 分组并投递批量写入任务。
     */
    public void dispatch(IMRecvInfo recvInfo,
                         List<ChannelTarget> targets,
                         EncodedSendInfo sharedEncoded,
                         boolean broadcastFrameReuse,
                         PushCallback callback) {
        if (targets == null || targets.isEmpty()) {
            return;
        }
        Map<EventLoop, List<ChannelTarget>> grouped = new IdentityHashMap<>();
        for (ChannelTarget target : targets) {
            Channel channel = target.ctx().channel();
            EventLoop eventLoop = channel.eventLoop();
            if (eventLoop == null || !channel.isActive()) {
                failureLogAggregator.recordCategory(PushFailureLogAggregator.FailureCategory.CHANNEL_INACTIVE, 1);
                callback.onNotFindChannel(target.receiver());
                continue;
            }
            grouped.computeIfAbsent(eventLoop, k -> new ArrayList<>()).add(target);
        }
        int cmd = (recvInfo != null && recvInfo.getCmd() != null)
                ? recvInfo.getCmd() : IMCmdType.GROUP_MESSAGE.code();
        int frameBytes = sharedEncoded != null ? Math.max(64, sharedEncoded.bytes().length) : 256;
        SlowChannelBackpressureManager.RecoverableIdentity recoverable = IMCmdType.PRIVATE_MESSAGE.code().equals(cmd)
                ? null
                : SlowChannelBackpressureManager.extractRecoverableIdentity(recvInfo != null ? recvInfo.getData() : null);
        long nowNanos = System.nanoTime();
        for (Map.Entry<EventLoop, List<ChannelTarget>> entry : grouped.entrySet()) {
            EventLoop eventLoop = entry.getKey();
            List<ChannelTarget> loopTargets = entry.getValue();
            if (eventLoop.isShuttingDown() || eventLoop.isShutdown()) {
                failTargets(loopTargets, PushFailureLogAggregator.FailureCategory.QUEUE_REJECTED,
                        new RejectedExecutionException("EventLoop is shutting down"), callback);
                continue;
            }
            LoopPushQueue loopQueue = loopQueues.computeIfAbsent(eventLoop, el -> {
                LoopPushQueue created = new LoopPushQueue(el);
                try {
                    el.terminationFuture().addListener(f -> loopQueues.remove(el, created));
                } catch (UnsupportedOperationException ignored) {
                    // EmbeddedEventLoop 不支持 terminationFuture
                }
                return created;
            });
            DispatchBatch batch = new DispatchBatch(
                    cmd, recvInfo, loopTargets, sharedEncoded, broadcastFrameReuse, frameBytes, recoverable, nowNanos, callback);
            if (!loopQueue.offer(batch)) {
                if (metrics != null) {
                    metrics.recordPushQueueRejected(loopTargets.size());
                }
                failTargets(loopTargets, PushFailureLogAggregator.FailureCategory.QUEUE_REJECTED,
                        new RejectedExecutionException("EventLoop push queue capacity exceeded"), callback);
                continue;
            }
            loopQueue.scheduleDrain();
        }
    }

    private void failTargets(List<ChannelTarget> targets,
                             PushFailureLogAggregator.FailureCategory category,
                             Throwable cause,
                             PushCallback callback) {
        failureLogAggregator.recordCategory(category, targets.size());
        for (ChannelTarget target : targets) {
            callback.onWriteFailure(target.receiver(), cause);
        }
    }

    private static final class DispatchBatch {
        final int cmd;
        final IMRecvInfo recvInfo;
        final List<ChannelTarget> targets;
        final EncodedSendInfo sharedEncoded;
        final boolean broadcastFrameReuse;
        final int frameBytes;
        final SlowChannelBackpressureManager.RecoverableIdentity recoverable;
        final long enqueueNanos;
        final PushCallback callback;
        int offset;

        DispatchBatch(int cmd,
                      IMRecvInfo recvInfo,
                      List<ChannelTarget> targets,
                      EncodedSendInfo sharedEncoded,
                      boolean broadcastFrameReuse,
                      int frameBytes,
                      SlowChannelBackpressureManager.RecoverableIdentity recoverable,
                      long enqueueNanos,
                      PushCallback callback) {
            this.cmd = cmd;
            this.recvInfo = recvInfo;
            this.targets = targets;
            this.sharedEncoded = sharedEncoded;
            this.broadcastFrameReuse = broadcastFrameReuse;
            this.frameBytes = frameBytes;
            this.recoverable = recoverable;
            this.enqueueNanos = enqueueNanos;
            this.callback = callback;
        }
    }

    private final class LoopPushQueue {
        private final EventLoop eventLoop;
        private final ConcurrentLinkedQueue<DispatchBatch> queue = new ConcurrentLinkedQueue<>();
        private final AtomicInteger queuedTargets = new AtomicInteger();
        private final AtomicLong queuedBytes = new AtomicLong();
        private final AtomicBoolean scheduled = new AtomicBoolean(false);

        LoopPushQueue(EventLoop eventLoop) {
            this.eventLoop = eventLoop;
        }

        boolean offer(DispatchBatch batch) {
            int count = batch.targets.size();
            long bytes = (long) batch.frameBytes * count;
            int maxTargets = Math.max(1, properties.getMaxPendingTargetsPerLoop());
            long maxBytes = Math.max(1024L, properties.getMaxPendingBytesPerLoop());

            int currentTargets = queuedTargets.get();
            long currentBytes = queuedBytes.get();
            if (currentTargets > 0 && (currentTargets + count > maxTargets || currentBytes + bytes > maxBytes)) {
                return false;
            }
            queuedTargets.addAndGet(count);
            queuedBytes.addAndGet(bytes);
            totalQueuedTargets.addAndGet(count);
            totalQueuedBytes.addAndGet(bytes);
            queue.offer(batch);
            return true;
        }

        void scheduleDrain() {
            if (scheduled.compareAndSet(false, true)) {
                submitDrainTask();
            }
        }

        private void submitDrainTask() {
            try {
                eventLoop.execute(this::drainChunk);
            } catch (RejectedExecutionException e) {
                scheduled.set(false);
                drainAllAsFailed(e);
            }
        }

        /**
         * 严格运行于所属 EventLoop 单线程：从队头按 FIFO 分段消费，防止新消息越过未写完的旧消息。
         */
        private void drainChunk() {
            int chunkBudget = Math.max(1, properties.getEventLoopChunkSize());
            int processed = 0;
            try {
                while (processed < chunkBudget) {
                    DispatchBatch batch = queue.peek();
                    if (batch == null) {
                        break;
                    }
                    if (batch.offset == 0 && metrics != null) {
                        metrics.recordEventLoopQueueWait(System.nanoTime() - batch.enqueueNanos);
                    }
                    int size = batch.targets.size();
                    int stepEnd = Math.min(size, batch.offset + (chunkBudget - processed));
                    int stepCount = stepEnd - batch.offset;
                    Long senderId = batch.recvInfo.getSender() != null ? batch.recvInfo.getSender().getId() : null;
                    for (int i = batch.offset; i < stepEnd; i++) {
                        ChannelTarget target = batch.targets.get(i);
                        writeSingleTarget(batch, target, senderId);
                    }
                    batch.offset = stepEnd;
                    processed += stepCount;
                    releaseBudget(stepCount, (long) stepCount * batch.frameBytes);
                    if (batch.offset >= size) {
                        queue.poll();
                    }
                }
            } finally {
                if (!queue.isEmpty()) {
                    // 仍有未处理完的批或后续批，保持 scheduled=true 并让出一次 EventLoop 轮询以处理读事件和心跳
                    submitDrainTask();
                } else {
                    scheduled.set(false);
                    if (!queue.isEmpty() && scheduled.compareAndSet(false, true)) {
                        submitDrainTask();
                    }
                }
            }
        }

        private void writeSingleTarget(DispatchBatch batch, ChannelTarget target, Long senderId) {
            IMUserInfo receiver = target.receiver();
            ChannelHandlerContext ctx = target.ctx();
            Channel channel = ctx.channel();
            // EventLoop 内复查通道仍活跃且用户绑定未过期/重绑
            ChannelHandlerContext bound = UserChannelCtxMap.getChannelCtx(receiver.getId(), receiver.getTerminal());
            if (!channel.isActive() || bound != ctx) {
                failureLogAggregator.recordCategory(PushFailureLogAggregator.FailureCategory.CHANNEL_INACTIVE, 1);
                batch.callback.onNotFindChannel(receiver);
                return;
            }
            Object outbound;
            if (batch.broadcastFrameReuse && batch.sharedEncoded != null) {
                outbound = batch.sharedEncoded;
            } else {
                IMSendInfo<Object> perReceiver = new IMSendInfo<>();
                perReceiver.setCmd(batch.cmd);
                perReceiver.setData(batch.recvInfo.getData());
                outbound = perReceiver;
            }
            if (backpressureManager != null && properties.isBackpressureEnabled()) {
                SlowChannelBackpressureManager.RecoverableIdentity effectiveRecoverable =
                        IMCmdType.PRIVATE_MESSAGE.code().equals(batch.cmd)
                                ? SlowChannelBackpressureManager.extractPrivateRecoverableIdentity(
                                        batch.recvInfo != null ? batch.recvInfo.getData() : null, receiver.getId())
                                : batch.recoverable;
                SlowChannelBackpressureManager.WriteDecision decision = backpressureManager.handleOutbound(
                        channel, outbound, batch.frameBytes, receiver, senderId, effectiveRecoverable, batch.callback);
                if (decision == SlowChannelBackpressureManager.WriteDecision.BUFFERED) {
                    // 等待 channelWritabilityChanged 排空时触发 callback
                    return;
                }
                if (decision == SlowChannelBackpressureManager.WriteDecision.DEGRADED_TO_SYNC) {
                    // 可恢复群消息已记入待核对尾序号，不再继续占用写缓冲
                    batch.callback.onWriteFailure(receiver,
                            new IllegalStateException("slow channel degraded to sync"));
                    return;
                }
                if (decision == SlowChannelBackpressureManager.WriteDecision.REJECTED_OR_CLOSED) {
                    batch.callback.onWriteFailure(receiver,
                            new IllegalStateException("slow channel closed or unwritable"));
                    return;
                }
            }
            long writeStartNs = System.nanoTime();
            try {
                ChannelFuture future;
                if (properties.isFlushCoalesceEnabled()) {
                    future = channel.write(outbound);
                    flushCoalescer.markDirty(channel);
                } else {
                    future = channel.writeAndFlush(outbound);
                }
                future.addListener(f -> {
                    if (metrics != null) {
                        metrics.recordPushWriteDuration(System.nanoTime() - writeStartNs);
                    }
                    if (f.isSuccess()) {
                        batch.callback.onWriteSuccess(receiver);
                    } else {
                        failureLogAggregator.recordFailure(f.cause(), senderId, receiver.getId());
                        batch.callback.onWriteFailure(receiver, f.cause());
                    }
                });
            } catch (Exception e) {
                failureLogAggregator.recordFailure(e, senderId, receiver.getId());
                batch.callback.onWriteFailure(receiver, e);
            }
        }

        private void releaseBudget(int targets, long bytes) {
            queuedTargets.addAndGet(-targets);
            queuedBytes.addAndGet(-bytes);
            totalQueuedTargets.addAndGet(-targets);
            totalQueuedBytes.addAndGet(-bytes);
        }

        private void drainAllAsFailed(Throwable cause) {
            DispatchBatch batch;
            while ((batch = queue.poll()) != null) {
                int remaining = batch.targets.size() - batch.offset;
                if (remaining > 0) {
                    releaseBudget(remaining, (long) remaining * batch.frameBytes);
                    failureLogAggregator.recordCategory(PushFailureLogAggregator.FailureCategory.QUEUE_REJECTED, remaining);
                    for (int i = batch.offset; i < batch.targets.size(); i++) {
                        batch.callback.onWriteFailure(batch.targets.get(i).receiver(), cause);
                    }
                }
            }
        }
    }
}
