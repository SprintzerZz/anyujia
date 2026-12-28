package com.bx.imserver.netty.processor;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSONObject;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.model.IMBatchSendResult;
import com.bx.imcommon.model.IMRecvInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMUserInfo;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.metrics.ServerPrometheusMetrics;
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import com.bx.imserver.netty.push.GroupPushDispatcher;
import com.bx.imserver.netty.push.GroupPushProperties;
import com.bx.imserver.netty.push.PushFailureLogAggregator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P4-10 / P4-11 私聊消息网关推送处理器：
 * <ul>
 *     <li>复用 {@link GroupPushDispatcher} 实现跨消息 EventLoop 批量调度、Flush 合并与慢连接背压（支持 {@code privateTails}）；</li>
 *     <li>接入 {@link PushFailureLogAggregator} 聚合推送异常，严禁在热路径打印明文消息正文；</li>
 *     <li>移除结果回传对无界 {@code ScheduledThreadPoolExecutor} 的冗余包装，直接非阻塞调用 {@link MQPublisher#sendAsync}；</li>
 *     <li>对 {@link IMSendCode#SUCCESS} 结果采用轻量载荷（仅携带 id 与 recvId），显著降低高频成功路径的 Kafka 序列化与带宽开销。</li>
 * </ul>
 */
@Slf4j
@Component
public class PrivateMessageProcessor extends AbstractMessageProcessor<IMRecvInfo> {

    private final MQPublisher mqPublisher;
    private final GroupPushProperties pushProperties;
    private final GroupPushDispatcher pushDispatcher;
    private final PushFailureLogAggregator failureLogAggregator;
    private final ServerPrometheusMetrics metrics;

    @Autowired
    public PrivateMessageProcessor(MQPublisher mqPublisher,
                                   ObjectProvider<GroupPushProperties> propertiesProvider,
                                   ObjectProvider<GroupPushDispatcher> dispatcherProvider,
                                   ObjectProvider<PushFailureLogAggregator> logAggregatorProvider,
                                   ObjectProvider<ServerPrometheusMetrics> metricsProvider) {
        this(mqPublisher,
                propertiesProvider == null ? new GroupPushProperties() : propertiesProvider.getIfAvailable(GroupPushProperties::new),
                dispatcherProvider == null ? null : dispatcherProvider.getIfAvailable(),
                logAggregatorProvider == null ? null : logAggregatorProvider.getIfAvailable(),
                metricsProvider == null ? null : metricsProvider.getIfAvailable());
    }

    public PrivateMessageProcessor(MQPublisher mqPublisher,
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
        if (recvInfo == null || CollectionUtil.isEmpty(recvInfo.getReceivers())) {
            return;
        }
        IMUserInfo sender = recvInfo.getSender();
        List<IMUserInfo> receivers = recvInfo.getReceivers();
        log.debug("接收到私聊消息，发送者:{},接收终端数:{}", sender != null ? sender.getId() : null, receivers.size());

        if (pushProperties.isEventLoopBatchEnabled() && pushDispatcher != null) {
            processWithDispatcher(recvInfo, sender, receivers);
        } else {
            processDirect(recvInfo, sender, receivers);
        }
    }

    private void processWithDispatcher(IMRecvInfo recvInfo, IMUserInfo sender, List<IMUserInfo> receivers) {
        EncodedSendInfo encoded;
        try {
            IMSendInfo<Object> sendInfo = new IMSendInfo<>();
            sendInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
            sendInfo.setData(recvInfo.getData());
            encoded = EncodedSendInfo.of(sendInfo);
        } catch (Exception e) {
            failureLogAggregator.recordFailure(e, sender != null ? sender.getId() : null, null);
            sendResult(recvInfo, receivers, IMSendCode.UNKONW_ERROR);
            return;
        }
        List<IMUserInfo> noChannelReceivers = null;
        List<GroupPushDispatcher.ChannelTarget> targets = new ArrayList<>(receivers.size());
        Map<String, String> connGenByTarget = new LinkedHashMap<>(receivers.size());
        AttributeKey<String> connGenAttr = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);
        for (IMUserInfo receiver : receivers) {
            ChannelHandlerContext channelCtx =
                    UserChannelCtxMap.getChannelCtx(receiver.getId(), receiver.getTerminal());
            if (channelCtx != null && channelCtx.channel().isActive()) {
                targets.add(new GroupPushDispatcher.ChannelTarget(receiver, channelCtx));
                String connGen = channelCtx.channel().attr(connGenAttr).get();
                if (StrUtil.isNotBlank(connGen)) {
                    connGenByTarget.put(receiver.getId() + ":" + receiver.getTerminal(), connGen);
                }
            } else {
                if (noChannelReceivers == null) {
                    noChannelReceivers = new ArrayList<>();
                }
                noChannelReceivers.add(receiver);
                log.debug("未找到channel，发送者:{},接收者:{}", sender != null ? sender.getId() : null, receiver.getId());
            }
        }
        if (noChannelReceivers != null) {
            recordPushResultMetric("not_find_channel", noChannelReceivers.size());
            sendResult(recvInfo, noChannelReceivers, IMSendCode.NOT_FIND_CHANNEL, null);
        }
        if (targets.isEmpty()) {
            return;
        }
        if (recvInfo.getCmd() == null) {
            recvInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
        }
        PrivatePushResultCollector collector = new PrivatePushResultCollector(recvInfo, targets.size(), connGenByTarget);
        pushDispatcher.dispatch(recvInfo, targets, encoded, true, collector);
    }

    private void processDirect(IMRecvInfo recvInfo, IMUserInfo sender, List<IMUserInfo> receivers) {
        List<IMUserInfo> noChannelReceivers = new ArrayList<>();
        List<IMUserInfo> errorReceivers = new ArrayList<>();
        List<PushTask> pushTasks = new ArrayList<>(receivers.size());
        Map<String, String> connGenByTarget = new LinkedHashMap<>(receivers.size());
        AttributeKey<String> connGenAttr = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);
        Long senderId = sender != null ? sender.getId() : null;
        for (IMUserInfo receiver : receivers) {
            try {
                ChannelHandlerContext channelCtx =
                        UserChannelCtxMap.getChannelCtx(receiver.getId(), receiver.getTerminal());
                if (!Objects.isNull(channelCtx)) {
                    String connGen = channelCtx.channel().attr(connGenAttr).get();
                    if (StrUtil.isNotBlank(connGen)) {
                        connGenByTarget.put(receiver.getId() + ":" + receiver.getTerminal(), connGen);
                    }
                    IMSendInfo<Object> sendInfo = new IMSendInfo<>();
                    sendInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
                    sendInfo.setData(recvInfo.getData());
                    pushTasks.add(new PushTask(receiver, channelCtx.channel().writeAndFlush(sendInfo)));
                } else {
                    noChannelReceivers.add(receiver);
                }
            } catch (Exception e) {
                errorReceivers.add(receiver);
                failureLogAggregator.recordFailure(e, senderId, receiver.getId());
            }
        }
        sendResult(recvInfo, noChannelReceivers, IMSendCode.NOT_FIND_CHANNEL, null);
        sendResult(recvInfo, errorReceivers, IMSendCode.UNKONW_ERROR, null);
        if (pushTasks.isEmpty()) {
            return;
        }
        PrivatePushResultCollector collector = new PrivatePushResultCollector(recvInfo, pushTasks.size(), connGenByTarget);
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

    private void recordPushResultMetric(String outcome, long count) {
        if (metrics != null && count > 0) {
            metrics.recordPushResult(outcome, count);
        }
    }

    /**
     * P4-10 直接非阻塞调用 {@link MQPublisher#sendAsync}（不再经无界 ScheduledThreadPoolExecutor），
     * 并在 SUCCESS 场景仅携带轻量 {id, recvId}，避免高频成功回传重复序列化完整消息体。
     */
    private void sendResult(IMRecvInfo recvInfo, List<IMUserInfo> receivers, IMSendCode sendCode) {
        sendResult(recvInfo, receivers, sendCode, null);
    }

    private void sendResult(IMRecvInfo recvInfo,
                            List<IMUserInfo> receivers,
                            IMSendCode sendCode,
                            Map<String, String> connGenByTarget) {
        if (!Boolean.TRUE.equals(recvInfo.getSendResult()) || CollectionUtil.isEmpty(receivers)) {
            return;
        }
        IMBatchSendResult<Object> result = new IMBatchSendResult<>();
        result.setSender(recvInfo.getSender());
        result.setReceivers(receivers);
        result.setCode(sendCode.code());
        result.setData(sendCode == IMSendCode.SUCCESS
                ? toLightweightSuccessPayload(recvInfo.getData())
                : recvInfo.getData());
        if (connGenByTarget != null && !connGenByTarget.isEmpty()) {
            Map<String, String> filtered = new LinkedHashMap<>(receivers.size());
            for (IMUserInfo r : receivers) {
                if (r != null && r.getId() != null && r.getTerminal() != null) {
                    String k = r.getId() + ":" + r.getTerminal();
                    String gen = connGenByTarget.get(k);
                    if (gen != null) {
                        filtered.put(k, gen);
                    }
                }
            }
            if (!filtered.isEmpty()) {
                result.setReceiverConnGens(filtered);
            }
        }
        String key = StrUtil.join(":", IMRedisKey.IM_RESULT_PRIVATE_QUEUE, recvInfo.getServiceName());
        String partitionKey = recvInfo.getSender() != null && recvInfo.getSender().getId() != null
                ? recvInfo.getSender().getId().toString() : null;
        mqPublisher.sendAsync(key, partitionKey, result);
    }

    /**
     * 抽取 PrivateMessageListener 在 SUCCESS 分支真正需要的最小字段（id + recvId），降低 Kafka 带宽占用。
     */
    static Object toLightweightSuccessPayload(Object rawData) {
        if (rawData instanceof JSONObject json) {
            Object id = json.get("id");
            Object recvId = json.get("recvId");
            if (id != null && recvId != null) {
                Map<String, Object> slim = new LinkedHashMap<>(2);
                slim.put("id", id);
                slim.put("recvId", recvId);
                return slim;
            }
        } else if (rawData instanceof Map<?, ?> map) {
            Object id = map.get("id");
            Object recvId = map.get("recvId");
            if (id != null && recvId != null) {
                Map<String, Object> slim = new LinkedHashMap<>(2);
                slim.put("id", id);
                slim.put("recvId", recvId);
                return slim;
            }
        }
        return rawData;
    }

    private final class PrivatePushResultCollector implements GroupPushDispatcher.PushCallback {
        private final IMRecvInfo recvInfo;
        private final boolean sendResultEnabled;
        private final Map<String, String> connGenByTarget;
        private final AtomicInteger pending;
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final Object lock = new Object();
        private List<IMUserInfo> successReceivers;
        private List<IMUserInfo> notFindChannelReceivers;
        private List<IMUserInfo> errorReceivers;

        PrivatePushResultCollector(IMRecvInfo recvInfo, int totalTargets, Map<String, String> connGenByTarget) {
            this.recvInfo = recvInfo;
            this.sendResultEnabled = Boolean.TRUE.equals(recvInfo.getSendResult());
            this.connGenByTarget = connGenByTarget;
            this.pending = new AtomicInteger(totalTargets);
        }

        @Override
        public void onWriteSuccess(IMUserInfo receiver) {
            recordPushResultMetric("success", 1);
            if (sendResultEnabled) {
                synchronized (lock) {
                    if (successReceivers == null) {
                        successReceivers = new ArrayList<>(4);
                    }
                    successReceivers.add(receiver);
                }
            }
            onOneDone();
        }

        @Override
        public void onNotFindChannel(IMUserInfo receiver) {
            recordPushResultMetric("not_find_channel", 1);
            if (sendResultEnabled) {
                synchronized (lock) {
                    if (notFindChannelReceivers == null) {
                        notFindChannelReceivers = new ArrayList<>(2);
                    }
                    notFindChannelReceivers.add(receiver);
                }
            }
            onOneDone();
        }

        @Override
        public void onWriteFailure(IMUserInfo receiver, Throwable cause) {
            recordPushResultMetric("write_failed", 1);
            if (sendResultEnabled) {
                synchronized (lock) {
                    if (errorReceivers == null) {
                        errorReceivers = new ArrayList<>(2);
                    }
                    errorReceivers.add(receiver);
                }
            }
            onOneDone();
        }

        private void onOneDone() {
            if (pending.decrementAndGet() == 0 && completed.compareAndSet(false, true) && sendResultEnabled) {
                sendResult(recvInfo, successReceivers, IMSendCode.SUCCESS, connGenByTarget);
                sendResult(recvInfo, notFindChannelReceivers, IMSendCode.NOT_FIND_CHANNEL, null);
                sendResult(recvInfo, errorReceivers, IMSendCode.UNKONW_ERROR, connGenByTarget);
            }
        }
    }
}
