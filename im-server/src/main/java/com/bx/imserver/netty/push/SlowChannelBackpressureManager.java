package com.bx.imserver.netty.push;

import com.alibaba.fastjson.JSONObject;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMSyncHintInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.util.AttributeKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * P3-08 单连接背压与慢连接分级隔离管理器（所有状态变更均在 Channel 所属 EventLoop 单线程内完成）：
 * <ol>
 *     <li>正常可写：若无挂起缓冲直接写出；有挂起缓冲先按 FIFO 排空，保证单连接严格有序。</li>
 *     <li>轻度积压（短暂不可写且未超帧数/字节/等待时长/全局内存四重边界）：放入连接有界待写队列等待恢复。</li>
 *     <li>中度/重度积压（持续不可写超过阈值或触发有界上限）：对携带 {@code (groupId, seqNo)} 的可恢复普通群消息降级为补拉，
 *         按会话合并记录最高待核对 {@code seqNo}；不可补拉消息绝不静默丢弃。</li>
 *     <li>异常慢连接（持续不可写超过 {@code slowCloseAfterMs}）：释放缓冲并主动断开连接，由客户端重连+尾部核对恢复。</li>
 *     <li>恢复可写（{@code channelWritabilityChanged}）：先排空有界缓冲，再下发 {@link IMCmdType#SYNC_HINT} 通知客户端立即核对尾消息。</li>
 * </ol>
 */
@Slf4j
@Component
public class SlowChannelBackpressureManager {

    static final AttributeKey<ChannelBackpressureState> BACKPRESSURE_ATTR =
            AttributeKey.valueOf("im_channel_backpressure_state");

    public enum WriteDecision {
        /** 允许直接写入 Channel */
        WRITE_NOW,
        /** 已进入该连接的有界待写队列等待可写恢复 */
        BUFFERED,
        /** 可恢复群消息已降级为补拉（已登记最高待核对 seqNo） */
        DEGRADED_TO_SYNC,
        /** 异常慢连接已主动关闭或无法安全缓冲/降级 */
        REJECTED_OR_CLOSED
    }

    public record RecoverableIdentity(long groupId, long seqNo, long peerUserId) {
        public RecoverableIdentity(long groupId, long seqNo) {
            this(groupId, seqNo, 0L);
        }

        public static RecoverableIdentity forPrivate(long peerUserId, long seqNo) {
            return new RecoverableIdentity(0L, seqNo, peerUserId);
        }

        public boolean isPrivate() {
            return peerUserId > 0 && groupId <= 0;
        }

        public boolean isValid() {
            return seqNo > 0 && (groupId > 0 || peerUserId > 0);
        }
    }

    public record PendingFrame(Object outbound,
                               int estimatedBytes,
                               long enqueueMs,
                               IMUserInfo receiver,
                               Long senderId,
                               RecoverableIdentity recoverable,
                               GroupPushDispatcher.PushCallback callback) {
    }

    private final GroupPushProperties properties;
    private final ChannelFlushCoalescer flushCoalescer;
    private final PushFailureLogAggregator failureLogAggregator;
    private final ServerPrometheusMetrics metrics;
    private final LongSupplier clockMs;
    private final AtomicLong globalBufferedBytes = new AtomicLong();
    private final AtomicInteger unwritableChannels = new AtomicInteger();

    @Autowired
    public SlowChannelBackpressureManager(GroupPushProperties properties,
                                          ChannelFlushCoalescer flushCoalescer,
                                          PushFailureLogAggregator failureLogAggregator,
                                          ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(properties, flushCoalescer, failureLogAggregator,
                metricsProvider == null ? null : metricsProvider.getIfAvailable(), System::currentTimeMillis);
    }

    public SlowChannelBackpressureManager(GroupPushProperties properties,
                                          ChannelFlushCoalescer flushCoalescer,
                                          PushFailureLogAggregator failureLogAggregator,
                                          ServerPrometheusMetrics metrics,
                                          LongSupplier clockMs) {
        this.properties = properties == null ? new GroupPushProperties() : properties;
        this.flushCoalescer = flushCoalescer;
        this.failureLogAggregator = failureLogAggregator;
        this.metrics = metrics;
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
        if (this.metrics != null) {
            this.metrics.registerPushQueueGauge(
                    "im.server.backpressure.buffered.bytes",
                    "Global buffered bytes across slow channels waiting for writability",
                    globalBufferedBytes,
                    AtomicLong::get);
            this.metrics.registerPushQueueGauge(
                    "im.server.backpressure.unwritable.channels",
                    "Current number of channels in unwritable state",
                    unwritableChannels,
                    AtomicInteger::get);
        }
    }

    public long getGlobalBufferedBytes() {
        return globalBufferedBytes.get();
    }

    public int getUnwritableChannelCount() {
        return unwritableChannels.get();
    }

    /**
     * 在 EventLoop 线程中判定当前普通群消息写入应直接写出、进入有界缓冲、降级补拉还是断开慢连接。
     */
    public WriteDecision handleOutbound(Channel channel,
                                        Object outbound,
                                        int estimatedBytes,
                                        IMUserInfo receiver,
                                        Long senderId,
                                        RecoverableIdentity recoverable,
                                        GroupPushDispatcher.PushCallback callback) {
        if (!properties.isBackpressureEnabled()) {
            return WriteDecision.WRITE_NOW;
        }
        if (channel == null || !channel.isActive()) {
            return WriteDecision.REJECTED_OR_CLOSED;
        }
        long now = clockMs.getAsLong();
        ChannelBackpressureState state = getOrCreateState(channel);

        if (channel.isWritable()) {
            markWritableIfNeeded(state);
            if (!state.pendingFrames.isEmpty()) {
                drainBufferedFrames(channel, state);
            }
            if (state.pendingFrames.isEmpty() && channel.isWritable()) {
                return WriteDecision.WRITE_NOW;
            }
        } else {
            markUnwritableIfNeeded(state, now);
        }

        // 1. 持续不可写超过异常慢连接阈值：清理缓冲并主动断开，让客户端重连 + 尾部核对恢复
        long unwritableDuration = state.unwritableSinceMs > 0 ? Math.max(0L, now - state.unwritableSinceMs) : 0L;
        if (unwritableDuration >= Math.max(1000L, properties.getSlowCloseAfterMs())) {
            closeAbnormalSlowChannel(channel, state, receiver);
            return WriteDecision.REJECTED_OR_CLOSED;
        }

        // 2. 检查是否进入中度/重度积压（持续不可写超阈值，或触发单连接帧数/字节/等待时长/全局字节四重上限）
        int frameBytes = Math.max(64, estimatedBytes);
        boolean oldestExpired = !state.pendingFrames.isEmpty()
                && (now - state.pendingFrames.peekFirst().enqueueMs()) >= Math.max(100L, properties.getMaxChannelBufferWaitMs());
        boolean severeOrFull = unwritableDuration >= Math.max(100L, properties.getSlowDegradeAfterMs())
                || oldestExpired
                || state.pendingFrames.size() >= Math.max(1, properties.getMaxChannelBufferFrames())
                || state.bufferedBytes + frameBytes > Math.max(1024L, properties.getMaxChannelBufferBytes())
                || globalBufferedBytes.get() + frameBytes > Math.max(4096L, properties.getMaxGlobalBufferBytes());

        if (!severeOrFull) {
            state.pendingFrames.addLast(new PendingFrame(
                    outbound, frameBytes, now, receiver, senderId, recoverable, callback));
            state.bufferedBytes += frameBytes;
            globalBufferedBytes.addAndGet(frameBytes);
            return WriteDecision.BUFFERED;
        }

        // 3. 仅当消息具备可补拉身份 (groupId/peerUserId, seqNo) 且开启降级时，允许降级为补拉并登记最高尾序号
        if (properties.isAllowDegradeToSync() && recoverable != null && recoverable.isValid()) {
            degradePendingAndCurrent(state, recoverable);
            return WriteDecision.DEGRADED_TO_SYNC;
        }

        // 不可补拉消息绝不静默丢弃：显式按写失败回报上层
        return WriteDecision.REJECTED_OR_CLOSED;
    }

    /**
     * Netty {@code channelWritabilityChanged} 回调：可写时先排空有界缓冲，再下发尾序号核对提示。
     */
    public void onWritabilityChanged(Channel channel) {
        if (!properties.isBackpressureEnabled() || channel == null) {
            return;
        }
        ChannelBackpressureState state = channel.attr(BACKPRESSURE_ATTR).get();
        if (!channel.isWritable()) {
            if (state == null) {
                state = getOrCreateState(channel);
            }
            markUnwritableIfNeeded(state, clockMs.getAsLong());
            return;
        }
        if (state == null) {
            return;
        }
        markWritableIfNeeded(state);
        if (!channel.isActive()) {
            releaseAllBuffered(state, false);
            return;
        }
        drainBufferedFrames(channel, state);
        if (channel.isWritable() && state.pendingFrames.isEmpty()
                && (!state.pendingSyncTailByGroup.isEmpty() || !state.pendingSyncTailByPrivate.isEmpty())) {
            sendSyncHint(channel, state);
        }
    }

    /**
     * 连接移除/关闭时彻底回收全局缓冲字节与不可写连接计数，防止泄漏。
     */
    public void onChannelRemoved(Channel channel) {
        if (channel == null) {
            return;
        }
        ChannelBackpressureState state = channel.attr(BACKPRESSURE_ATTR).getAndSet(null);
        if (state == null) {
            return;
        }
        markWritableIfNeeded(state);
        releaseAllBuffered(state, true);
        state.pendingSyncTailByGroup.clear();
        state.pendingSyncTailByPrivate.clear();
    }

    /**
     * 从群消息 payload 中提取可补拉身份 {@code (groupId, seqNo)}；无法确认可补拉时返回 null。
     */
    public static RecoverableIdentity extractRecoverableIdentity(Object data) {
        if (data == null) {
            return null;
        }
        if (data instanceof JSONObject json) {
            Long gid = json.getLong("groupId");
            Long seq = json.getLong("seqNo");
            if (gid != null && gid > 0 && seq != null && seq > 0) {
                return new RecoverableIdentity(gid, seq);
            }
            return null;
        }
        if (data instanceof Map<?, ?> map) {
            Long gid = asPositiveLong(map.get("groupId"));
            Long seq = asPositiveLong(map.get("seqNo"));
            if (gid != null && seq != null) {
                return new RecoverableIdentity(gid, seq);
            }
            return null;
        }
        return null;
    }

    /**
     * P4-11 从私聊消息 payload 中提取可补拉身份 {@code (peerUserId, seqNo)}：
     * <ul>
     *     <li>严格仅允许已持久化类型（0~7 常规消息/业务卡片、10 撤回、20/21 提示、40/41 通话记录）且携带 id > 0 & seqNo > 0；</li>
     *     <li>WebRTC 实时信令（100~299）、已读/回执（11/12）、好友控制消息（80~84）等绝不返回可补拉身份，严禁静默降级；</li>
     *     <li>根据当前接收终端所属 userId 正确计算对端 peerUserId（兼容发送方多端同步场景）。</li>
     * </ul>
     */
    public static RecoverableIdentity extractPrivateRecoverableIdentity(Object data, Long receiverUserId) {
        if (data == null || receiverUserId == null) {
            return null;
        }
        Long id = null;
        Long seq = null;
        Long sendId = null;
        Long recvId = null;
        Integer type = null;
        if (data instanceof JSONObject json) {
            id = json.getLong("id");
            seq = json.getLong("seqNo");
            sendId = json.getLong("sendId");
            recvId = json.getLong("recvId");
            type = json.getInteger("type");
        } else if (data instanceof Map<?, ?> map) {
            id = asPositiveLong(map.get("id"));
            seq = asPositiveLong(map.get("seqNo"));
            sendId = asPositiveLong(map.get("sendId"));
            recvId = asPositiveLong(map.get("recvId"));
            Long typeL = asNonNegativeLong(map.get("type"));
            type = typeL == null ? null : typeL.intValue();
        }
        if (id == null || id <= 0 || seq == null || seq <= 0 || sendId == null || recvId == null) {
            return null;
        }
        if (!isRecoverablePrivateType(type)) {
            return null;
        }
        long peerUserId = receiverUserId.equals(sendId) ? recvId : sendId;
        if (peerUserId <= 0) {
            return null;
        }
        return RecoverableIdentity.forPrivate(peerUserId, seq);
    }

    private static boolean isRecoverablePrivateType(Integer type) {
        if (type == null) {
            return false;
        }
        return (type >= 0 && type <= 7) || type == 10 || type == 20 || type == 21 || type == 40 || type == 41;
    }

    private static Long asNonNegativeLong(Object v) {
        if (v instanceof Number n) {
            long l = n.longValue();
            return l >= 0 ? l : null;
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                long l = Long.parseLong(s.trim());
                return l >= 0 ? l : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long asPositiveLong(Object v) {
        if (v instanceof Number n) {
            long l = n.longValue();
            return l > 0 ? l : null;
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                long l = Long.parseLong(s.trim());
                return l > 0 ? l : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void drainBufferedFrames(Channel channel, ChannelBackpressureState state) {
        int writtenSinceFlush = 0;
        int totalDrained = 0;
        int maxDrainPerTurn = Math.max(1, properties.getMaxChannelBufferFrames());
        while (channel.isActive() && channel.isWritable() && !state.pendingFrames.isEmpty() && totalDrained < maxDrainPerTurn) {
            PendingFrame frame = state.pendingFrames.pollFirst();
            state.bufferedBytes -= frame.estimatedBytes();
            globalBufferedBytes.addAndGet(-frame.estimatedBytes());
            writtenSinceFlush++;
            totalDrained++;
            try {
                ChannelFuture future = channel.write(frame.outbound());
                future.addListener(f -> {
                    if (f.isSuccess()) {
                        frame.callback().onWriteSuccess(frame.receiver());
                    } else {
                        if (failureLogAggregator != null) {
                            failureLogAggregator.recordFailure(f.cause(), frame.senderId(), frame.receiver().getId());
                        }
                        frame.callback().onWriteFailure(frame.receiver(), f.cause());
                    }
                });
            } catch (Exception e) {
                if (failureLogAggregator != null) {
                    failureLogAggregator.recordFailure(e, frame.senderId(), frame.receiver().getId());
                }
                frame.callback().onWriteFailure(frame.receiver(), e);
            }
            // 触达高水位时立即 flush 探测内核写缓冲真实可用性：若真满则 isWritable 仍为 false 自动停写
            if (!channel.isWritable() && channel.isActive()) {
                ChannelFlushCoalescer.clearPendingState(channel);
                channel.flush();
                writtenSinceFlush = 0;
            }
        }
        if (writtenSinceFlush > 0 && channel.isActive()) {
            ChannelFlushCoalescer.clearPendingState(channel);
            channel.flush();
        }
    }

    private void degradePendingAndCurrent(ChannelBackpressureState state, RecoverableIdentity current) {
        long degradedCount = 1L;
        recordDegradedTail(state, current);
        // 同时将当前连接缓冲中已有可补拉帧一并折算为尾序号，尽快释放内存压力
        int size = state.pendingFrames.size();
        for (int i = 0; i < size; i++) {
            PendingFrame frame = state.pendingFrames.pollFirst();
            if (frame == null) {
                break;
            }
            if (frame.recoverable() != null) {
                state.bufferedBytes -= frame.estimatedBytes();
                globalBufferedBytes.addAndGet(-frame.estimatedBytes());
                recordDegradedTail(state, frame.recoverable());
                degradedCount++;
                // 已折算为可补拉恢复，释放原 PushResultCollector 的等待计数
                frame.callback().onWriteFailure(frame.receiver(),
                        new IllegalStateException("slow channel degraded to sync"));
            } else {
                state.pendingFrames.addLast(frame);
            }
        }
        if (metrics != null) {
            metrics.recordBackpressureDegraded(degradedCount);
        }
    }

    private void recordDegradedTail(ChannelBackpressureState state, RecoverableIdentity id) {
        if (id.isPrivate()) {
            if (state.pendingSyncTailByPrivate.size() >= 128
                    && !state.pendingSyncTailByPrivate.containsKey(id.peerUserId())) {
                Long oldestKey = state.pendingSyncTailByPrivate.keySet().iterator().next();
                state.pendingSyncTailByPrivate.remove(oldestKey);
            }
            state.pendingSyncTailByPrivate.merge(id.peerUserId(), id.seqNo(), Math::max);
            return;
        }
        if (state.pendingSyncTailByGroup.size() >= 128
                && !state.pendingSyncTailByGroup.containsKey(id.groupId())) {
            // 有界保护：保留最新群尾提示
            Long oldestKey = state.pendingSyncTailByGroup.keySet().iterator().next();
            state.pendingSyncTailByGroup.remove(oldestKey);
        }
        state.pendingSyncTailByGroup.merge(id.groupId(), id.seqNo(), Math::max);
    }

    private void sendSyncHint(Channel channel, ChannelBackpressureState state) {
        Map<Long, Long> groupSnapshot = state.pendingSyncTailByGroup.isEmpty()
                ? null : new LinkedHashMap<>(state.pendingSyncTailByGroup);
        Map<Long, Long> privateSnapshot = state.pendingSyncTailByPrivate.isEmpty()
                ? null : new LinkedHashMap<>(state.pendingSyncTailByPrivate);
        state.pendingSyncTailByGroup.clear();
        state.pendingSyncTailByPrivate.clear();
        IMSendInfo<IMSyncHintInfo> hint = new IMSendInfo<>();
        hint.setCmd(IMCmdType.SYNC_HINT.code());
        hint.setData(new IMSyncHintInfo(groupSnapshot, privateSnapshot));
        ChannelFlushCoalescer.clearPendingState(channel);
        channel.writeAndFlush(hint);
        if (metrics != null) {
            metrics.recordBackpressureSyncHint();
        }
    }

    private void closeAbnormalSlowChannel(Channel channel, ChannelBackpressureState state, IMUserInfo receiver) {
        releaseAllBuffered(state, true);
        state.pendingSyncTailByGroup.clear();
        state.pendingSyncTailByPrivate.clear();
        markWritableIfNeeded(state);
        if (metrics != null) {
            metrics.recordBackpressureClosed();
        }
        log.warn("慢连接持续不可写超阈值，主动关闭等待重连补拉: channel={}, userId={}",
                channel.id().asShortText(), receiver != null ? receiver.getId() : null);
        channel.close();
    }

    private void releaseAllBuffered(ChannelBackpressureState state, boolean notifyFailure) {
        PendingFrame frame;
        while ((frame = state.pendingFrames.pollFirst()) != null) {
            state.bufferedBytes -= frame.estimatedBytes();
            globalBufferedBytes.addAndGet(-frame.estimatedBytes());
            if (notifyFailure && frame.callback() != null) {
                frame.callback().onWriteFailure(frame.receiver(),
                        new IllegalStateException("slow channel closed before flush"));
            }
        }
        state.bufferedBytes = 0L;
    }

    private void markUnwritableIfNeeded(ChannelBackpressureState state, long now) {
        if (state.unwritableSinceMs == 0L) {
            state.unwritableSinceMs = now;
            unwritableChannels.incrementAndGet();
        }
    }

    private void markWritableIfNeeded(ChannelBackpressureState state) {
        if (state.unwritableSinceMs != 0L) {
            state.unwritableSinceMs = 0L;
            unwritableChannels.updateAndGet(v -> Math.max(0, v - 1));
        }
    }

    private ChannelBackpressureState getOrCreateState(Channel channel) {
        ChannelBackpressureState state = channel.attr(BACKPRESSURE_ATTR).get();
        if (state == null) {
            state = new ChannelBackpressureState();
            channel.attr(BACKPRESSURE_ATTR).set(state);
        }
        return state;
    }

    static final class ChannelBackpressureState {
        final ArrayDeque<PendingFrame> pendingFrames = new ArrayDeque<>();
        final Map<Long, Long> pendingSyncTailByGroup = new LinkedHashMap<>();
        final Map<Long, Long> pendingSyncTailByPrivate = new LinkedHashMap<>();
        long bufferedBytes;
        long unwritableSinceMs;
    }
}
