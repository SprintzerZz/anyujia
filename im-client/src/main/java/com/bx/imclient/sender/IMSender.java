package com.bx.imclient.sender;

import cn.hutool.core.collection.CollUtil;
import com.bx.imclient.listener.MessageListenerMulticaster;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMListenerType;
import com.bx.imcommon.enums.IMSendCode;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.*;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.util.RouteKeyUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Service
@RequiredArgsConstructor
public class IMSender {

    @Autowired
    private RedisMQTemplate redisMQTemplate;

    private final MQPublisher mqPublisher;

    @Value("${spring.application.name}")
    private String appName;

    private final MessageListenerMulticaster listenerMulticaster;

    public <T> void sendSystemMessage(IMSystemMessage<T> message) {
        // 根据群聊每个成员所连的IM-server，进行分组
        Map<String, IMUserInfo> sendMap = new LinkedHashMap<>();
        for (Integer terminal : message.getRecvTerminals()) {
            message.getRecvIds().forEach(id -> {
                String key = IMRedisKey.userServerIdKey(id, terminal);
                sendMap.put(key, new IMUserInfo(id, terminal));
            });
        }
        // 批量拉取
        List<Object> serverIds = redisMQTemplate.opsForValue().multiGet(sendMap.keySet());
        // 格式:map<服务器id,list<接收方>>
        Map<Integer, List<IMUserInfo>> serverMap = new HashMap<>();
        List<IMUserInfo> offLineUsers = new LinkedList<>();
        int idx = 0;
        for (Map.Entry<String, IMUserInfo> entry : sendMap.entrySet()) {
            Integer serverId = (Integer)serverIds.get(idx++);
            if (!Objects.isNull(serverId)) {
                List<IMUserInfo> list = serverMap.computeIfAbsent(serverId, o -> new LinkedList<>());
                list.add(entry.getValue());
            } else {
                // 加入离线列表
                offLineUsers.add(entry.getValue());
            }
        }
        // 逐个server发送
        for (Map.Entry<Integer, List<IMUserInfo>> entry : serverMap.entrySet()) {
            IMRecvInfo recvInfo = new IMRecvInfo();
            recvInfo.setCmd(IMCmdType.SYSTEM_MESSAGE.code());
            recvInfo.setReceivers(new LinkedList<>(entry.getValue()));
            recvInfo.setServiceName(appName);
            recvInfo.setSendResult(message.getSendResult());
            recvInfo.setData(message.getData());
            // 推送至队列
            String key = String.join(":", IMRedisKey.IM_MESSAGE_SYSTEM_QUEUE, entry.getKey().toString());
            mqPublisher.send(key, recvInfo);
        }
        // 对离线用户回复消息状态
        if (message.getSendResult() && !offLineUsers.isEmpty()) {
            IMBatchSendResult<T> result = new IMBatchSendResult<>();
            result.setReceivers(offLineUsers);
            result.setCode(IMSendCode.NOT_ONLINE.code());
            result.setData(message.getData());
            listenerMulticaster.multicast(IMListenerType.SYSTEM_MESSAGE, List.of(result));
        }
    }

    public <T> void sendPrivateMessage(IMPrivateMessage<T> message) {
        IMBatchPrivateMessage<T> batch = toBatchPrivateMessage(message);
        sendBatchPrivateMessage(batch);
    }

    /**
     * P4-04 / P4-06 按网关节点及发送方多端独立发送私聊消息并返回投递明细：
     * 单个网关节点 Kafka 发送失败时不会中断其余健康节点与离线推送回调，失败终端记录在报告中供补偿重查路由重试。
     */
    public <T> PrivateDispatchReport sendPrivateMessageWithReport(IMPrivateMessage<T> message) {
        IMBatchPrivateMessage<T> batch = toBatchPrivateMessage(message);
        return sendBatchPrivateMessageWithReport(batch);
    }

    private <T> IMBatchPrivateMessage<T> toBatchPrivateMessage(IMPrivateMessage<T> message) {
        IMBatchPrivateMessage<T> batch = new IMBatchPrivateMessage<>();
        batch.setSender(message.getSender());
        if (!Objects.isNull(message.getRecvId())) {
            batch.setRecvIds(List.of(message.getRecvId()));
        }
        batch.setRecvTerminals(message.getRecvTerminals());
        batch.setSendToSelf(message.getSendToSelf());
        batch.setSendResult(message.getSendResult());
        batch.setData(message.getData());
        batch.setRouteKey(message.getRouteKey());
        return batch;
    }

    public <T> void sendBatchPrivateMessage(IMBatchPrivateMessage<T> message) {
        PrivateDispatchReport report = sendBatchPrivateMessageWithReport(message);
        if (report.hasFailures()) {
            throw new IllegalStateException("私聊消息部分或全部网关节点 Kafka 投递失败, failedRecv="
                    + report.getFailedReceivers().size() + ", failedSelf=" + report.getFailedSelfTargets().size());
        }
    }

    public <T> PrivateDispatchReport sendBatchPrivateMessageWithReport(IMBatchPrivateMessage<T> message) {
        List<Long> recvIds = message.getRecvIds();
        List<Integer> recvTerminals = message.getRecvTerminals();
        IMUserInfo sender = message.getSender();
        List<IMUserInfo> recvTargets = new ArrayList<>();
        if (!CollUtil.isEmpty(recvIds) && !CollUtil.isEmpty(recvTerminals)) {
            for (Integer terminal : recvTerminals) {
                for (Long id : recvIds) {
                    recvTargets.add(new IMUserInfo(id, terminal));
                }
            }
        }
        List<IMUserInfo> selfTargets = new ArrayList<>();
        if (Boolean.TRUE.equals(message.getSendToSelf()) && sender != null && sender.getId() != null) {
            Long senderId = sender.getId();
            for (Integer terminal : IMTerminalType.validCodes()) {
                if (terminal.equals(sender.getTerminal())) {
                    continue;
                }
                selfTargets.add(new IMUserInfo(senderId, terminal));
            }
        }
        return sendPrivateTargetsWithReport(sender, recvTargets, selfTargets,
                message.getSendResult(), message.getData(), message.getRouteKey());
    }

    /**
     * P4-04 / P4-06 针对指定的接收终端集合与发送方其他终端集合重新查询当前在线网关并投递，
     * 避免用户重连切换网关后持续向旧 serverId 重试；若重试时 App 终端已离线，自动通过 listenerMulticaster 触发离线推送兜底。
     */
    public <T> PrivateDispatchReport sendPrivateTargetsWithReport(IMUserInfo sender,
                                                                  List<IMUserInfo> recvTargets,
                                                                  List<IMUserInfo> selfTargets,
                                                                  Boolean sendResult,
                                                                  T data,
                                                                  String routeKey) {
        PrivateDispatchReport report = new PrivateDispatchReport();
        Map<String, IMUserInfo> recvKeyToUser = new LinkedHashMap<>();
        if (!CollUtil.isEmpty(recvTargets)) {
            for (IMUserInfo target : recvTargets) {
                if (target != null && target.getId() != null && target.getTerminal() != null) {
                    recvKeyToUser.put(IMRedisKey.userServerIdKey(target.getId(), target.getTerminal()), target);
                }
            }
        }
        Map<String, IMUserInfo> selfKeyToUser = new LinkedHashMap<>();
        if (!CollUtil.isEmpty(selfTargets)) {
            for (IMUserInfo target : selfTargets) {
                if (target != null && target.getId() != null && target.getTerminal() != null) {
                    selfKeyToUser.put(IMRedisKey.userServerIdKey(target.getId(), target.getTerminal()), target);
                }
            }
        }
        int recvKeyCount = recvKeyToUser.size();
        int totalKeys = recvKeyCount + selfKeyToUser.size();
        List<Object> serverIds = Collections.emptyList();
        if (totalKeys > 0) {
            List<String> keys = new ArrayList<>(totalKeys);
            keys.addAll(recvKeyToUser.keySet());
            keys.addAll(selfKeyToUser.keySet());
            serverIds = redisMQTemplate.opsForValue().multiGet(keys);
        }
        List<PrivateSubmit> submits = new ArrayList<>();
        List<IMUserInfo> offlineUsers = new ArrayList<>();
        if (!recvKeyToUser.isEmpty()) {
            Map<Integer, List<IMUserInfo>> serverMap = new HashMap<>(16);
            int idx = 0;
            for (Map.Entry<String, IMUserInfo> entry : recvKeyToUser.entrySet()) {
                Integer serverId = (serverIds != null && idx < serverIds.size()) ? (Integer) serverIds.get(idx) : null;
                idx++;
                if (serverId != null) {
                    serverMap.computeIfAbsent(serverId, k -> new ArrayList<>()).add(entry.getValue());
                } else {
                    offlineUsers.add(entry.getValue());
                }
            }
            for (Map.Entry<Integer, List<IMUserInfo>> entry : serverMap.entrySet()) {
                Integer serverId = entry.getKey();
                List<IMUserInfo> targets = entry.getValue();
                submits.add(submitPrivate(serverId, sender, targets, sendResult, data, routeKey, false));
            }
        }
        if (!selfKeyToUser.isEmpty()) {
            Map<Integer, List<IMUserInfo>> selfServerMap = new HashMap<>(4);
            int idx = recvKeyCount;
            for (Map.Entry<String, IMUserInfo> entry : selfKeyToUser.entrySet()) {
                Integer serverId = (serverIds != null && idx < serverIds.size()) ? (Integer) serverIds.get(idx) : null;
                idx++;
                if (serverId != null) {
                    selfServerMap.computeIfAbsent(serverId, k -> new ArrayList<>()).add(entry.getValue());
                }
            }
            for (Map.Entry<Integer, List<IMUserInfo>> entry : selfServerMap.entrySet()) {
                Integer serverId = entry.getKey();
                List<IMUserInfo> targets = entry.getValue();
                submits.add(submitPrivate(serverId, sender, targets, false, data, routeKey, true));
            }
        }
        collectPrivateResults(submits, report);
        report.recordOfflineReceivers(offlineUsers);
        if (Boolean.TRUE.equals(sendResult) && !offlineUsers.isEmpty()) {
            IMBatchSendResult<T> result = new IMBatchSendResult<>();
            result.setSender(sender);
            result.setReceivers(offlineUsers);
            result.setCode(IMSendCode.NOT_ONLINE.code());
            result.setData(data);
            listenerMulticaster.multicast(IMListenerType.PRIVATE_MESSAGE, List.of(result));
        }
        return report;
    }

    public <T> void sendGroupMessage(IMGroupMessage<T> message) {
        GroupDispatchReport report = sendGroupMessageWithReport(message);
        if (report.hasFailures()) {
            throw new IllegalStateException("群消息部分或全部网关节点 Kafka 投递失败, failedServers="
                    + report.getFailedServerReceivers().keySet());
        }
    }

    /**
     * P3-10 按节点独立发送群消息并返回投递明细：
     * 单个网关节点 Kafka 发送失败时不会中断其余健康节点投递，失败节点及其接收终端记录在报告中供补偿重试。
     */
    public <T> GroupDispatchReport sendGroupMessageWithReport(IMGroupMessage<T> message) {
        GroupDispatchReport report = new GroupDispatchReport();
        // 根据群聊每个成员所连的IM-server，进行分组
        List<Long> recvIds = message.getRecvIds();
        List<Integer> recvTerminals = message.getRecvTerminals();
        List<IMUserInfo> offlineUsers = new ArrayList<>();
        IMUserInfo sender = message.getSender();
        // 接收方：redisKey → 用户信息（LinkedHashMap 保证遍历顺序与 multiGet 结果下标一致）
        Map<String, IMUserInfo> recvKeyToUser = new LinkedHashMap<>();
        if (!CollUtil.isEmpty(recvIds) && !CollUtil.isEmpty(recvTerminals)) {
            for (Integer terminal : recvTerminals) {
                for (Long id : recvIds) {
                    String key = IMRedisKey.userServerIdKey(id, terminal);
                    recvKeyToUser.put(key, new IMUserInfo(id, terminal));
                }
            }
        }
        // 发送方其它终端：与 selfKeys 按下标一一对应
        List<String> selfKeys = new ArrayList<>();
        List<Integer> selfOtherTerminals = null;
        if (message.getSendToSelf()) {
            Long senderId = sender.getId();
            List<Integer> terminals = IMTerminalType.validCodes();
            selfOtherTerminals = new ArrayList<>(terminals.size());
            for (Integer terminal : terminals) {
                if (terminal.equals(sender.getTerminal())) {
                    continue;
                }
                selfKeys.add(IMRedisKey.userServerIdKey(senderId, terminal));
                selfOtherTerminals.add(terminal);
            }
        }
        int recvKeyCount = recvKeyToUser.size();
        int totalKeys = recvKeyCount + selfKeys.size();
        List<Object> serverIds = Collections.emptyList();
        if (totalKeys > 0) {
            List<String> keys = new ArrayList<>(totalKeys);
            keys.addAll(recvKeyToUser.keySet());
            keys.addAll(selfKeys);
            // 批量拉取
            serverIds = redisMQTemplate.opsForValue().multiGet(keys);
        }
        if (!recvKeyToUser.isEmpty()) {
            // 格式:map<服务器id,list<接收方>>
            Map<Integer, List<IMUserInfo>> serverMap = new HashMap<>(16);
            int idx = 0;
            for (Map.Entry<String, IMUserInfo> entry : recvKeyToUser.entrySet()) {
                Integer serverId = (Integer)serverIds.get(idx++);
                if (serverId != null) {
                    serverMap.computeIfAbsent(serverId, k -> new ArrayList<>()).add(entry.getValue());
                } else {
                    // 加入离线列表
                    offlineUsers.add(entry.getValue());
                }
            }
            // 逐个server独立发送，单节点失败不中断其他节点
            for (Map.Entry<Integer, List<IMUserInfo>> entry : serverMap.entrySet()) {
                Integer serverId = entry.getKey();
                List<IMUserInfo> targets = entry.getValue();
                report.recordServerOnlineCount(serverId, targets.size());
                try {
                    pushGroupMessage(serverId, sender, targets, message.getSendResult(), message.getData(),
                            message.getRouteKey());
                    report.recordServerSuccess(serverId);
                } catch (RuntimeException e) {
                    log.error("群消息投递至网关节点失败, serverId:{}, routeKey:{}, targets:{}",
                            serverId, message.getRouteKey(), targets.size(), e);
                    report.recordServerFailure(serverId, targets);
                }
            }
        }
        // 推送给自己的其他终端
        if (!selfKeys.isEmpty()) {
            Long senderId = sender.getId();
            for (int i = 0; i < selfKeys.size(); i++) {
                Integer serverId = (Integer)serverIds.get(recvKeyCount + i);
                if (serverId != null) {
                    List<IMUserInfo> receivers = List.of(new IMUserInfo(senderId, selfOtherTerminals.get(i)));
                    try {
                        pushGroupMessage(serverId, sender, receivers, false, message.getData(), message.getRouteKey());
                    } catch (RuntimeException e) {
                        log.warn("群消息同步至发送者其他终端失败, serverId:{}, userId:{}", serverId, senderId, e);
                    }
                }
            }
        }
        report.setOfflineTargetCount(offlineUsers.size());
        // 对离线用户回复消息状态
        if (message.getSendResult() && !offlineUsers.isEmpty()) {
            IMBatchSendResult<T> result = new IMBatchSendResult<>();
            result.setReceivers(offlineUsers);
            result.setCode(IMSendCode.NOT_ONLINE.code());
            result.setData(message.getData());
            listenerMulticaster.multicast(IMListenerType.GROUP_MESSAGE, List.of(result));
        }
        return report;
    }

    /** 供 P3-10 补偿服务仅针对失败网关节点重发原始群消息，不重复推送已成功节点。 */
    public <T> void pushGroupMessageToServer(Integer serverId, IMUserInfo sender, List<IMUserInfo> receivers,
                                             Boolean sendResult, T data, String routeKey) {
        pushGroupMessage(serverId, sender, receivers, sendResult, data, routeKey);
    }

    public Map<Long, List<IMTerminalType>> getOnlineTerminal(List<Long> userIds) {
        if (CollUtil.isEmpty(userIds)) {
            return Collections.emptyMap();
        }
        // 把所有用户的key都存起来
        Map<String, IMUserInfo> userMap = new LinkedHashMap<>();
        for (Long id : userIds) {
            for (Integer terminal : IMTerminalType.validCodes()) {
                String key = IMRedisKey.userServerIdKey(id, terminal);
                userMap.put(key, new IMUserInfo(id, terminal));
            }
        }
        // 批量拉取
        List<Object> serverIds = redisMQTemplate.opsForValue().multiGet(userMap.keySet());
        int idx = 0;
        Map<Long, List<IMTerminalType>> onlineMap = new HashMap<>();
        for (Map.Entry<String, IMUserInfo> entry : userMap.entrySet()) {
            // serverid有值表示用户在线
            if (serverIds.get(idx++) != null) {
                IMUserInfo userInfo = entry.getValue();
                List<IMTerminalType> terminals = onlineMap.computeIfAbsent(userInfo.getId(), o -> new LinkedList<>());
                terminals.add(IMTerminalType.fromCode(userInfo.getTerminal()));
            }
        }
        // 去重并返回
        return onlineMap;
    }

    public List<IMTerminalType> getOnlineTerminal(Long userId) {
        List<IMTerminalType> terminals = new LinkedList<>();
        for (Integer terminal : IMTerminalType.validCodes()) {
            IMTerminalType type = IMTerminalType.fromCode(terminal);
            if (isOnline(userId, type)) {
                terminals.add(type);
            }
        }
        return terminals;
    }

    public Boolean isOnline(Long userId, IMTerminalType terminal) {
        String key = IMRedisKey.userServerIdKey(userId, terminal.code());
        return redisMQTemplate.hasKey(key);
    }

    public Boolean isOnline(Long userId) {
        List<Integer> validCodes = IMTerminalType.validCodes();
        List<String> keys = new ArrayList<>(validCodes.size());
        for (Integer terminal : validCodes) {
            keys.add(IMRedisKey.userServerIdKey(userId, terminal));
        }
        Long count = redisMQTemplate.countExistingKeys(keys);
        return count != null && count > 0;
    }

    public List<Long> getOnlineUser(List<Long> userIds) {
        return new LinkedList<>(getOnlineTerminal(userIds).keySet());
    }

    /**
     * 强制用户所有在线终端下线
     */
    public void forceLogout(Long userId, Integer type, String reason) {
        for (Integer terminal : IMTerminalType.validCodes()) {
            String key = IMRedisKey.userServerIdKey(userId, terminal);
            Object serverId = redisMQTemplate.opsForValue().get(key);
            if (Objects.isNull(serverId)) {
                continue;
            }
            IMForceLogoutInfo logoutInfo = new IMForceLogoutInfo();
            logoutInfo.setUserId(userId);
            logoutInfo.setTerminal(terminal);
            logoutInfo.setType(type);
            logoutInfo.setReason(reason);
            logoutInfo.setAdminCommand(Boolean.TRUE);
            String queueKey = String.join(":", IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE, serverId.toString());
            mqPublisher.send(queueKey, "u:" + userId, logoutInfo);
        }
    }

    /** 封装私聊 {@link IMRecvInfo} 并按会话路由键入对应 IM-server 的 Kafka 私聊分区 */
    private record PrivateSubmit(List<IMUserInfo> targets, boolean self, CompletableFuture<Void> ack) {}

    // 所有节点先按原顺序提交。单个请求共享一次等待预算，结果只在调用线程汇总。
    private void collectPrivateResults(List<PrivateSubmit> submits, PrivateDispatchReport report) {
        if (submits.isEmpty()) {
            return;
        }
        CompletableFuture<?>[] acks = submits.stream().map(PrivateSubmit::ack).toArray(CompletableFuture[]::new);
        try {
            CompletableFuture.allOf(acks).get(mqPublisher.getSendTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException failure) {
            log.warn("私聊发布未全部确认，按目标保留补偿任务，原因={}", failure.toString());
        }
        for (PrivateSubmit submit : submits) {
            boolean success = submit.ack().isDone() && !submit.ack().isCompletedExceptionally();
            if (submit.self()) {
                if (success) report.recordSelfTargetsSuccess(submit.targets());
                else report.recordSelfTargetsFailure(submit.targets());
            } else {
                if (success) report.recordReceiversSuccess(submit.targets());
                else report.recordReceiversFailure(submit.targets());
            }
        }
    }

    private <T> PrivateSubmit submitPrivate(Integer serverId, IMUserInfo sender, List<IMUserInfo> receivers,
                                        Boolean sendResult, T data, String routeKey, boolean self) {
        IMRecvInfo recvInfo = new IMRecvInfo();
        recvInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
        recvInfo.setSender(sender);
        recvInfo.setReceivers(receivers);
        recvInfo.setServiceName(appName);
        recvInfo.setSendResult(sendResult);
        recvInfo.setData(data);
        String queueKey = String.join(":", IMRedisKey.IM_MESSAGE_PRIVATE_QUEUE, serverId.toString());
        try {
            return new PrivateSubmit(receivers, self, mqPublisher.sendAsync(queueKey,
                    resolvePrivateRouteKey(routeKey, sender, receivers), recvInfo));
        } catch (RuntimeException failure) {
            return new PrivateSubmit(receivers, self, CompletableFuture.failedFuture(failure));
        }
    }

    /** 封装群聊 {@link IMRecvInfo} 并按群路由键入对应 IM-server 的 Kafka 群聊分区 */
    private <T> void pushGroupMessage(Integer serverId, IMUserInfo sender, List<IMUserInfo> receivers,
                                      Boolean sendResult, T data, String routeKey) {
        IMRecvInfo recvInfo = new IMRecvInfo();
        recvInfo.setCmd(IMCmdType.GROUP_MESSAGE.code());
        recvInfo.setSender(sender);
        recvInfo.setReceivers(receivers);
        recvInfo.setServiceName(appName);
        recvInfo.setSendResult(sendResult);
        recvInfo.setData(data);
        String queueKey = String.join(":", IMRedisKey.IM_MESSAGE_GROUP_QUEUE, serverId.toString());
        // 推送至多分区节点队列（按群路由键尽量保持同群局部有序）
        mqPublisher.send(queueKey, resolveGroupRouteKey(routeKey, sender), recvInfo);
    }

    static String resolvePrivateRouteKey(String explicitKey, IMUserInfo sender, List<IMUserInfo> receivers) {
        if (explicitKey != null && !explicitKey.isEmpty()) {
            return explicitKey;
        }
        Long senderId = sender == null ? null : sender.getId();
        if (senderId != null && receivers != null && !receivers.isEmpty() && receivers.get(0).getId() != null) {
            Long recvId = receivers.get(0).getId();
            return RouteKeyUtil.privateRouteKey(senderId, recvId);
        }
        return senderId == null ? null : ("u:" + senderId);
    }

    static String resolveGroupRouteKey(String explicitKey, IMUserInfo sender) {
        if (explicitKey != null && !explicitKey.isEmpty()) {
            return explicitKey;
        }
        return (sender == null || sender.getId() == null) ? null : ("u:" + sender.getId());
    }
}
