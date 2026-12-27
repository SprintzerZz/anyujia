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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;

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
        sendBatchPrivateMessage(batch);
    }

    public <T> void sendBatchPrivateMessage(IMBatchPrivateMessage<T> message) {
        List<Long> recvIds = message.getRecvIds();
        List<Integer> recvTerminals = message.getRecvTerminals();
        List<IMUserInfo> offlineUsers = new ArrayList<>();
        IMUserInfo sender = message.getSender();
        // 接收方：redisKey → 接收用户信息（LinkedHashMap 保证遍历顺序与下方 multiGet 结果下标一致）
        Map<String, IMUserInfo> recvKeyToUser = new LinkedHashMap<>();
        if (!CollUtil.isEmpty(recvIds) && !CollUtil.isEmpty(recvTerminals)) {
            for (Integer terminal : recvTerminals) {
                for (Long id : recvIds) {
                    String key = IMRedisKey.userServerIdKey(id, terminal);
                    recvKeyToUser.put(key, new IMUserInfo(id, terminal));
                }
            }
        }
        // 发送方其它终端：与 selfKeys 按下标一一对应，用于根据 multiGet 结果推送同步消息
        List<String> selfKeys = new ArrayList<>();
        List<Integer> selfOtherTerminals = null;
        if (message.getSendToSelf()) {
            Long senderId = sender.getId();
            List<Integer> terminals = IMTerminalType.codes();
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
        int selfKeyCount = selfKeys.size();
        int totalKeys = recvKeyCount + selfKeyCount;
        // 一次 MGET：先全部接收方 key，再全部「自己其它终端」key；结果前半段对应接收方，后半段从 recvKeyCount 起对应 sendToSelf
        List<Object> serverIds = Collections.emptyList();
        if (totalKeys > 0) {
            List<String> keys = new ArrayList<>(totalKeys);
            keys.addAll(recvKeyToUser.keySet());
            keys.addAll(selfKeys);
            serverIds = redisMQTemplate.opsForValue().multiGet(keys);
        }
        // 按 IM-server 分组后写入私聊队列；无 serverId 的记入离线列表
        if (!recvKeyToUser.isEmpty()) {
            Map<Integer, List<IMUserInfo>> serverMap = new HashMap<>(16);
            int idx = 0;
            for (Map.Entry<String, IMUserInfo> entry : recvKeyToUser.entrySet()) {
                Integer serverId = (Integer)serverIds.get(idx++);
                if (serverId != null) {
                    serverMap.computeIfAbsent(serverId, k -> new ArrayList<>()).add(entry.getValue());
                } else {
                    offlineUsers.add(entry.getValue());
                }
            }
            for (Map.Entry<Integer, List<IMUserInfo>> entry : serverMap.entrySet()) {
                pushPrivateMessage(entry.getKey(), sender, entry.getValue(), message.getSendResult(),
                        message.getData(), message.getRouteKey());
            }
        }
        // 自己的其它终端在线则入队；sendResult 固定 false，与单条私聊「同步给自己」行为一致
        if (!selfKeys.isEmpty()) {
            Long senderId = sender.getId();
            for (int i = 0; i < selfKeys.size(); i++) {
                Integer serverId = (Integer)serverIds.get(recvKeyCount + i);
                if (serverId != null) {
                    List<IMUserInfo> receivers = List.of(new IMUserInfo(senderId, selfOtherTerminals.get(i)));
                    pushPrivateMessage(serverId, sender, receivers, false, message.getData(), message.getRouteKey());
                }
            }
        }
        // 需要回推发送结果时，将离线接收方一次性回调给业务侧
        if (message.getSendResult() && !offlineUsers.isEmpty()) {
            IMBatchSendResult<T> result = new IMBatchSendResult<>();
            result.setSender(message.getSender());
            result.setReceivers(offlineUsers);
            result.setCode(IMSendCode.NOT_ONLINE.code());
            result.setData(message.getData());
            listenerMulticaster.multicast(IMListenerType.PRIVATE_MESSAGE, List.of(result));
        }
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
            List<Integer> terminals = IMTerminalType.codes();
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
            for (Integer terminal : IMTerminalType.codes()) {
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
        for (Integer terminal : IMTerminalType.codes()) {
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
        List<String> keys = new ArrayList<>(IMTerminalType.codes().size());
        for (Integer terminal : IMTerminalType.codes()) {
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
        for (Integer terminal : IMTerminalType.codes()) {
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
            String queueKey = String.join(":", IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE, serverId.toString());
            mqPublisher.send(queueKey, "u:" + userId, logoutInfo);
        }
    }

    /** 封装私聊 {@link IMRecvInfo} 并按会话路由键入对应 IM-server 的 Kafka 私聊分区 */
    private <T> void pushPrivateMessage(Integer serverId, IMUserInfo sender, List<IMUserInfo> receivers,
                                        Boolean sendResult, T data, String routeKey) {
        IMRecvInfo recvInfo = new IMRecvInfo();
        recvInfo.setCmd(IMCmdType.PRIVATE_MESSAGE.code());
        recvInfo.setSender(sender);
        recvInfo.setReceivers(receivers);
        recvInfo.setServiceName(appName);
        recvInfo.setSendResult(sendResult);
        recvInfo.setData(data);
        String queueKey = String.join(":", IMRedisKey.IM_MESSAGE_PRIVATE_QUEUE, serverId.toString());
        mqPublisher.send(queueKey, resolvePrivateRouteKey(routeKey, sender, receivers), recvInfo);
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
            long min = Math.min(senderId, recvId);
            long max = Math.max(senderId, recvId);
            return "p:" + min + ":" + max;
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
