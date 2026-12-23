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
import com.bx.imserver.netty.EncodedSendInfo;
import com.bx.imserver.netty.UserChannelCtxMap;
import io.netty.channel.ChannelHandlerContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@RequiredArgsConstructor
public class GroupMessageProcessor extends AbstractMessageProcessor<IMRecvInfo> {

    private final MQPublisher mqPublisher;
    private final ScheduledThreadPoolExecutor EXECUTOR = ThreadPoolExecutorFactory.getThreadPoolExecutor();

    /** 对照实验开关（默认 true 复用预编码广播帧；设为 false 时按接收者逐条序列化） */
    @Value("${im.bench.broadcast-frame-reuse:true}")
    private boolean broadcastFrameReuse = true;

    /** 对照实验开关（默认 false 降噪；设为 true 时还原 58be3e1f 热路径 INFO/ERROR 日志） */
    @Value("${im.bench.hot-log-enabled:false}")
    private boolean hotLogEnabled = false;

    @Override
    public void process(IMRecvInfo recvInfo) {
        IMUserInfo sender = recvInfo.getSender();
        List<IMUserInfo> receivers = recvInfo.getReceivers();
        if (hotLogEnabled) {
            log.info("接收到群消息，发送者:{},接收用户数量:{}，内容:{}", sender.getId(), receivers.size(), recvInfo.getData());
        } else {
            log.debug("接收到群消息，发送者:{},接收用户数量:{}", sender.getId(), receivers.size());
        }
        List<IMUserInfo> noChannelReceivers = new ArrayList<>();
        List<IMUserInfo> errorReceivers = new ArrayList<>();
        List<PushTask> pushTasks = new ArrayList<>(receivers.size());
        EncodedSendInfo encoded = null;
        if (broadcastFrameReuse) {
            IMSendInfo<Object> sendInfo = new IMSendInfo<>();
            sendInfo.setCmd(IMCmdType.GROUP_MESSAGE.code());
            sendInfo.setData(recvInfo.getData());
            try {
                encoded = EncodedSendInfo.of(sendInfo);
            } catch (Exception e) {
                log.error("群消息序列化失败,发送者:{},内容:{}", sender.getId(), recvInfo.getData(), e);
                sendResult(recvInfo, receivers, IMSendCode.UNKONW_ERROR);
                return;
            }
        }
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
                    noChannelReceivers.add(receiver);
                    if (hotLogEnabled) {
                        log.error("未找到channel,发送者:{},接收id:{}，内容:{}", sender.getId(), receiver.getId(),
                            recvInfo.getData());
                    } else {
                        log.debug("未找到channel,发送者:{},接收id:{}", sender.getId(), receiver.getId());
                    }
                }
            } catch (Exception e) {
                errorReceivers.add(receiver);
                log.error("发送消息异常,发送者:{},接收id:{}，内容:{}", sender.getId(), receiver.getId(),
                    recvInfo.getData(), e);
            }
        }
        sendResult(recvInfo, noChannelReceivers, IMSendCode.NOT_FIND_CHANNEL);
        sendResult(recvInfo, errorReceivers, IMSendCode.UNKONW_ERROR);
        listenPushResults(recvInfo, sender, pushTasks);
    }

    private void listenPushResults(IMRecvInfo recvInfo, IMUserInfo sender, List<PushTask> pushTasks) {
        if (!Boolean.TRUE.equals(recvInfo.getSendResult()) || CollectionUtil.isEmpty(pushTasks)) {
            return;
        }
        List<IMUserInfo> successReceivers = Collections.synchronizedList(new ArrayList<>(pushTasks.size()));
        List<IMUserInfo> asyncErrorReceivers = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger pendingPush = new AtomicInteger(pushTasks.size());
        AtomicBoolean loopFinished = new AtomicBoolean(false);
        // 最后一个 listener 与循环结束后的检查可能同时看到 pending==0，用 CAS 保证结果只回推一次
        AtomicBoolean completed = new AtomicBoolean(false);
        Runnable tryComplete = () -> {
            if (loopFinished.get() && pendingPush.get() == 0 && completed.compareAndSet(false, true)) {
                sendResult(recvInfo, successReceivers, IMSendCode.SUCCESS);
                sendResult(recvInfo, asyncErrorReceivers, IMSendCode.UNKONW_ERROR);
            }
        };
        for (PushTask task : pushTasks) {
            IMUserInfo receiver = task.getReceiver();
            task.getFuture().addListener(f -> {
                if (f.isSuccess()) {
                    successReceivers.add(receiver);
                } else {
                    asyncErrorReceivers.add(receiver);
                    log.error("消息推送失败,发送者:{},接收id:{}，内容:{}", sender.getId(), receiver.getId(),
                        recvInfo.getData(), f.cause());
                }
                pendingPush.decrementAndGet();
                tryComplete.run();
            });
        }
        loopFinished.set(true);
        tryComplete.run();
    }

    private void sendResult(IMRecvInfo recvInfo, List<IMUserInfo> receivers, IMSendCode sendCode) {
        if (Boolean.TRUE.equals(recvInfo.getSendResult()) && CollectionUtil.isNotEmpty(receivers)) {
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
    }
}
