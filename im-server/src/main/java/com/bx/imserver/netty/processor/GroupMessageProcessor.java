package com.bx.imserver.netty.processor;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.model.IMBatchSendResult;
import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.util.ThreadPoolExecutorFactory;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import com.bx.imserver.netty.push.GroupPushDispatcher;
import com.bx.imserver.netty.push.GroupPushProperties;
import com.bx.imserver.netty.push.PushFailureLogAggregator;
import com.bx.imserver.netty.push.PushResultMode;
import io.netty.channel.ChannelHandlerContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Component
public class GroupMessageProcessor extends AbstractMessageProcessor<IMRecvInfo> {

    private final MQPublisher mqPublisher;
    private final GroupPushProperties pushProperties;
    private final GroupPushDispatcher pushDispatcher;
    private final PushFailureLogAggregator failureLogAggregator;
    private final ServerPrometheusMetrics metrics;
    private final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();

    /** 对照实验开关（默认 true 复用预编码广播帧；设为 false 时按接收者逐条序列化） */
    @Value("${im.bench.broadcast-frame-reuse:true}")
    private boolean broadcastFrameReuse = true;

    /** 对照实验开关（默认 false 降噪；设为 true 时还原 58be3e1f 热路径 INFO/ERROR 日志） */
    @Value("${im.bench.hot-log-enabled:false}")
    private boolean hotLogEnabled = false;

    @Autowired
    public GroupMessageProcessor(MQPublisher mqPublisher,
                                 GroupPushProperties pushProperties,
                                 GroupPushDispatcher pushDispatcher,
                                 PushFailureLogAggregator failureLogAggregator,
                                 ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(mqPublisher, pushProperties, pushDispatcher, failureLogAggregator,
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public GroupMessageProcessor(MQPublisher mqPublisher,
                                 GroupPushProperties pushProperties,
                                 GroupPushDispatcher pushDispatcher,
                                 PushFailureLogAggregator failureLogAggregator,
                                 ServerPrometheusMetrics metrics) {
        this.mqPublisher = mqPublisher;
        this.pushProperties = pushProperties == null ? new GroupPushProperties() : pushProperties;
        this.pushDispatcher = pushDispatcher;
        this.failureLogAggregator = failureLogAggregator == null
                ? new PushFailureLogAggregator(this.pushProperties, metrics) : failureLogAggregator;
        this.metrics = metrics;
    }

    @Override
    public void process(IMRecvInfo recvInfo) {
        IMUserInfo sender = recvInfo.getSender();
        List<IMUserInfo> receivers = recvInfo.getReceivers();
        if (CollectionUtil.isEmpty(receivers)) {
            return;
        }
        if (hotLogEnabled) {
            log.info("接收到群消息，发送者:{},接收用户数量:{}，内容:{}", sender.getId(), receivers.size(), recvInfo.getData());
        } else {
            log.debug("接收到群消息，发送者:{},接收用户数量:{}", sender.getId(), receivers.size());
        }
        EncodedSendInfo encoded = null;
        if (broadcastFrameReuse) {
            IMSendInfo<Object> sendInfo = new IMSendInfo<>();
            sendInfo.setCmd(IMCmdType.GROUP_MESSAGE.code());
            sendInfo.setData(recvInfo.getData());
            try {
                encoded = EncodedSendInfo.of(sendInfo);
            } catch (Exception e) {
                failureLogAggregator.recordFailure(e, sender != null ? sender.getId() : null, null);
                sendResult(recvInfo, receivers, IMSendCode.UNKONW_ERROR);
                return;
            }
        }

        if (pushProperties.isEventLoopBatchEnabled() && pushDispatcher != null) {
            processWithEventLoopBatch(recvInfo, sender, receivers, encoded);
        } else {
            processLegacyDirect(recvInfo, sender, receivers, encoded);
        }
    }

    private void processWithEventLoopBatch(IMRecvInfo recvInfo,
                                           IMUserInfo sender,
                                           List<IMUserInfo> receivers,
                                           EncodedSendInfo encoded) {
        List<IMUserInfo> noChannelReceivers = null;
        List<GroupPushDispatcher.ChannelTarget> targets = new ArrayList<>(receivers.size());
        for (IMUserInfo receiver : receivers) {
            ChannelHandlerContext channelCtx =
                    UserChannelCtxMap.getChannelCtx(receiver.getId(), receiver.getTerminal());
            if (channelCtx != null && channelCtx.channel().isActive()) {
                targets.add(new GroupPushDispatcher.ChannelTarget(receiver, channelCtx));
            } else {
                if (noChannelReceivers == null) {
                    noChannelReceivers = new ArrayList<>();
                }
                noChannelReceivers.add(receiver);
                if (hotLogEnabled) {
                    log.error("未找到channel,发送者:{},接收id:{}", sender.getId(), receiver.getId());
                } else {
                    log.debug("未找到channel,发送者:{},接收id:{}", sender.getId(), receiver.getId());
                }
            }
        }
        if (noChannelReceivers != null) {
            recordPushResultMetric("not_find_channel", noChannelReceivers.size());
            sendResult(recvInfo, noChannelReceivers, IMSendCode.NOT_FIND_CHANNEL);
        }
        if (targets.isEmpty()) {
            return;
        }
        PushResultCollector collector = new PushResultCollector(recvInfo, targets.size(), effectiveResultMode());
        pushDispatcher.dispatch(recvInfo, targets, encoded, broadcastFrameReuse, collector);
    }

    private void processLegacyDirect(IMRecvInfo recvInfo,
                                     IMUserInfo sender,
                                     List<IMUserInfo> receivers,
                                     EncodedSendInfo encoded) {
        List<IMUserInfo> noChannelReceivers = null;
        List<IMUserInfo> errorReceivers = null;
        List<PushTask> pushTasks = new ArrayList<>(receivers.size());
        for (IMUserInfo receiver : receivers) {
            try {
                ChannelHandlerContext channelCtx =
                        UserChannelCtxMap.getChannelCtx(receiver.getId(), receiver.getTerminal());
                if (!Objects.isNull(channelCtx)) {
                    Object outbound;
                    if (broadcastFrameReuse) {
                        outbound = encoded;
                    } else {
                        IMSendInfo<Object> perReceiver = new IMSendInfo<>();
                        perReceiver.setCmd(IMCmdType.GROUP_MESSAGE.code());
                        perReceiver.setData(recvInfo.getData());
                        outbound = perReceiver;
                    }
                    pushTasks.add(new PushTask(receiver, channelCtx.channel().writeAndFlush(outbound)));
                } else {
                    if (noChannelReceivers == null) {
                        noChannelReceivers = new ArrayList<>();
                    }
                    noChannelReceivers.add(receiver);
                    if (hotLogEnabled) {
                        log.error("未找到channel,发送者:{},接收id:{}", sender.getId(), receiver.getId());
                    } else {
                        log.debug("未找到channel,发送者:{},接收id:{}", sender.getId(), receiver.getId());
                    }
                }
            } catch (Exception e) {
                if (errorReceivers == null) {
                    errorReceivers = new ArrayList<>();
                }
                errorReceivers.add(receiver);
                failureLogAggregator.recordFailure(e, sender != null ? sender.getId() : null, receiver.getId());
            }
        }
        if (noChannelReceivers != null) {
            recordPushResultMetric("not_find_channel", noChannelReceivers.size());
            sendResult(recvInfo, noChannelReceivers, IMSendCode.NOT_FIND_CHANNEL);
        }
        if (errorReceivers != null) {
            recordPushResultMetric("write_failed", errorReceivers.size());
            sendResult(recvInfo, errorReceivers, IMSendCode.UNKONW_ERROR);
        }
        if (pushTasks.isEmpty()) {
            return;
        }
        PushResultCollector collector = new PushResultCollector(recvInfo, pushTasks.size(), effectiveResultMode());
        Long senderId = sender != null ? sender.getId() : null;
        for (PushTask task : pushTasks) {
            IMUserInfo receiver = task.getReceiver();
            task.getFuture().addListener(f -> {
                if (f.isSuccess()) {
                    collector.onWriteSuccess(receiver);
                } else {
                    failureLogAggregator.recordFailure(f.cause(), senderId, receiver.getId());
                    collector.onWriteFailure(receiver, f.cause());
                }
            });
        }
    }

    private PushResultMode effectiveResultMode() {
        PushResultMode mode = pushProperties.getResultMode();
        return mode == null ? PushResultMode.ALL : mode;
    }

    private void recordPushResultMetric(String outcome, long count) {
        if (metrics != null && count > 0) {
            metrics.recordPushResult(outcome, count);
        }
    }

    private void sendResult(IMRecvInfo recvInfo, List<IMUserInfo> receivers, IMSendCode sendCode) {
        if (!Boolean.TRUE.equals(recvInfo.getSendResult()) || CollectionUtil.isEmpty(receivers)) {
            return;
        }
        PushResultMode mode = effectiveResultMode();
        if (mode == PushResultMode.NONE) {
            return;
        }
        if (mode == PushResultMode.FAILURE_ONLY && sendCode == IMSendCode.SUCCESS) {
            return;
        }
        EXECUTOR.execute(() -> {
            IMBatchSendResult<Object> result = new IMBatchSendResult<>();
            result.setSender(recvInfo.getSender());
            result.setReceivers(receivers);
            result.setCode(sendCode.code());
            result.setData(recvInfo.getData());
            String key = StrUtil.join(":", IMRedisKey.IM_RESULT_GROUP_QUEUE, recvInfo.getServiceName());
            mqPublisher.sendAsync(key, result);
        });
    }

    /**
     * 按 {@link PushResultMode} 汇总单条群消息的全部异步推送结果：
     * <ul>
     *     <li>{@code ALL}: 分配成功与失败列表并按旧语义回传 Kafka；</li>
     *     <li>{@code FAILURE_ONLY}: 零成功列表分配，仅懒分配失败/无通道列表并回传 Kafka；</li>
     *     <li>{@code NONE}: 仅维护本地指标计数，不回传 Kafka。</li>
     * </ul>
     */
    private final class PushResultCollector implements GroupPushDispatcher.PushCallback {
        private final IMRecvInfo recvInfo;
        private final PushResultMode mode;
        private final boolean sendResultEnabled;
        private final AtomicInteger pending;
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final List<IMUserInfo> successReceivers;
        private final Object failureLock = new Object();
        private List<IMUserInfo> notFindReceivers;
        private List<IMUserInfo> errorReceivers;

        PushResultCollector(IMRecvInfo recvInfo, int expectedCount, PushResultMode mode) {
            this.recvInfo = recvInfo;
            this.mode = mode;
            this.sendResultEnabled = Boolean.TRUE.equals(recvInfo.getSendResult());
            this.pending = new AtomicInteger(expectedCount);
            this.successReceivers = (sendResultEnabled && mode == PushResultMode.ALL)
                    ? Collections.synchronizedList(new ArrayList<>(expectedCount))
                    : null;
        }

        @Override
        public void onWriteSuccess(IMUserInfo receiver) {
            recordPushResultMetric("success", 1);
            if (successReceivers != null) {
                successReceivers.add(receiver);
            }
            onOneCompleted();
        }

        @Override
        public void onNotFindChannel(IMUserInfo receiver) {
            recordPushResultMetric("not_find_channel", 1);
            if (sendResultEnabled && mode != PushResultMode.NONE) {
                synchronized (failureLock) {
                    if (notFindReceivers == null) {
                        notFindReceivers = new ArrayList<>();
                    }
                    notFindReceivers.add(receiver);
                }
            }
            onOneCompleted();
        }

        @Override
        public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
            recordPushResultMetric("write_failed", 1);
            if (sendResultEnabled && mode != PushResultMode.NONE) {
                synchronized (failureLock) {
                    if (errorReceivers == null) {
                        errorReceivers = new ArrayList<>();
                    }
                    errorReceivers.add(receiver);
                }
            }
            onOneCompleted();
        }

        private void onOneCompleted() {
            if (pending.decrementAndGet() == 0 && completed.compareAndSet(false, true)) {
                if (!sendResultEnabled || mode == PushResultMode.NONE) {
                    return;
                }
                if (successReceivers != null && !successReceivers.isEmpty()) {
                    sendResult(recvInfo, successReceivers, IMSendCode.SUCCESS);
                }
                List<IMUserInfo> notFind;
                List<IMUserInfo> errors;
                synchronized (failureLock) {
                    notFind = notFindReceivers;
                    errors = errorReceivers;
                }
                if (notFind != null && !notFind.isEmpty()) {
                    sendResult(recvInfo, notFind, IMSendCode.NOT_FIND_CHANNEL);
                }
                if (errors != null && !errors.isEmpty()) {
                    sendResult(recvInfo, errors, IMSendCode.UNKONW_ERROR);
                }
            }
        }
    }
}
