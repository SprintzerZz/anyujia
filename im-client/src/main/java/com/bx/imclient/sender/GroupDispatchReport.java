package com.bx.imclient.sender;

import com.bx.imcommon.model.IMUserInfo;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P3-10 群消息按网关节点投递的结果明细：
 * 记录成功节点、失败节点及对应接收终端、各节点在线终端数，供部分失败补偿与 P3-09 在线分布估算复用。
 */
@Getter
public class GroupDispatchReport {

    private final List<Integer> succeededServers = new ArrayList<>();
    private final Map<Integer, List<IMUserInfo>> failedServerReceivers = new LinkedHashMap<>();
    private final Map<Integer, Integer> onlineCountByServer = new LinkedHashMap<>();
    private int totalOnlineTargets;
    private int offlineTargetCount;

    public void recordServerOnlineCount(Integer serverId, int count) {
        if (serverId != null && count > 0) {
            onlineCountByServer.merge(serverId, count, Integer::sum);
            totalOnlineTargets += count;
        }
    }

    public void recordServerSuccess(Integer serverId) {
        if (serverId != null && !succeededServers.contains(serverId)) {
            succeededServers.add(serverId);
        }
    }

    public void recordServerFailure(Integer serverId, List<IMUserInfo> receivers) {
        if (serverId != null && receivers != null && !receivers.isEmpty()) {
            failedServerReceivers.computeIfAbsent(serverId, k -> new ArrayList<>()).addAll(receivers);
        }
    }

    public void setOfflineTargetCount(int offlineTargetCount) {
        this.offlineTargetCount = Math.max(0, offlineTargetCount);
    }

    public boolean hasFailures() {
        return !failedServerReceivers.isEmpty();
    }

    public boolean allFailed() {
        return succeededServers.isEmpty() && !failedServerReceivers.isEmpty();
    }

    public Map<Integer, List<IMUserInfo>> getFailedServerReceiversView() {
        return Collections.unmodifiableMap(failedServerReceivers);
    }
}
