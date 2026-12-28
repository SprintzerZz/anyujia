package com.bx.imclient.sender;

import com.bx.imcommon.model.IMUserInfo;
import lombok.Getter;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * P4-04 / P4-06 私聊按网关节点与多端同步投递的结果明细：
 * 按终端粒度记录成功、失败、离线与发送方多端同步失败列表，
 * 供补偿服务在重试时重新查询最新在线网关（而非绑定旧 serverId）及触发离线推送兜底。
 */
@Getter
public class PrivateDispatchReport {

    private final List<IMUserInfo> succeededReceivers = new ArrayList<>();
    private final List<IMUserInfo> failedReceivers = new ArrayList<>();
    private final List<IMUserInfo> offlineReceivers = new ArrayList<>();
    private final List<IMUserInfo> succeededSelfTargets = new ArrayList<>();
    private final List<IMUserInfo> failedSelfTargets = new ArrayList<>();

    public void recordReceiversSuccess(List<IMUserInfo> targets) {
        if (targets != null && !targets.isEmpty()) {
            succeededReceivers.addAll(targets);
        }
    }

    public void recordReceiversFailure(List<IMUserInfo> targets) {
        if (targets != null && !targets.isEmpty()) {
            failedReceivers.addAll(targets);
        }
    }

    public void recordOfflineReceivers(List<IMUserInfo> targets) {
        if (targets != null && !targets.isEmpty()) {
            offlineReceivers.addAll(targets);
        }
    }

    public void recordSelfTargetsSuccess(List<IMUserInfo> targets) {
        if (targets != null && !targets.isEmpty()) {
            succeededSelfTargets.addAll(targets);
        }
    }

    public void recordSelfTargetsFailure(List<IMUserInfo> targets) {
        if (targets != null && !targets.isEmpty()) {
            failedSelfTargets.addAll(targets);
        }
    }

    public boolean hasFailures() {
        return !failedReceivers.isEmpty() || !failedSelfTargets.isEmpty();
    }

    public List<IMUserInfo> getFailedReceiversView() {
        return Collections.unmodifiableList(failedReceivers);
    }

    public List<IMUserInfo> getFailedSelfTargetsView() {
        return Collections.unmodifiableList(failedSelfTargets);
    }
}
