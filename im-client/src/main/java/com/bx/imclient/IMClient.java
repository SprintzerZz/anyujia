package com.bx.imclient;

import com.bx.imclient.sender.GroupDispatchReport;
import com.bx.imclient.sender.IMSender;
import com.bx.imclient.sender.PrivateDispatchReport;
import com.bx.imcommon.enums.IMTerminalType;
import com.bx.imcommon.model.IMBatchPrivateMessage;
import com.bx.imcommon.model.IMGroupMessage;
import com.bx.imcommon.model.IMPrivateMessage;
import com.bx.imcommon.model.IMSystemMessage;
import com.bx.imcommon.model.IMUserInfo;
import lombok.AllArgsConstructor;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

@Configuration
@AllArgsConstructor
public class IMClient {

    private final IMSender imSender;

    /**
     * 判断用户是否在线
     *
     * @param userId 用户id
     */
    public Boolean isOnline(Long userId){
        return imSender.isOnline(userId);
    }

    /**
     * 判断用户是否在线
     *
     * @param userId 用户id
     * @param terminal 终端可惜
     */
    public Boolean isOnline(Long userId,IMTerminalType terminal){
        return imSender.isOnline(userId,terminal);
    }


    /**
     * 判断多个用户是否在线
     *
     * @param userIds 用户id列表
     * @return 在线的用户列表
     */
    public List<Long> getOnlineUser(List<Long> userIds){
        return imSender.getOnlineUser(userIds);
    }


    /**
     * 判断多个用户是否在线
     *
     * @param userIds 用户id列表
     * @return 在线的用户终端
     */
    public Map<Long,List<IMTerminalType>> getOnlineTerminal(List<Long> userIds){
        return imSender.getOnlineTerminal(userIds);
    }

    /**
     * 强制用户所有在线终端下线
     *
     * @param userId 用户id
     * @param type   下线类型，见 IMForceLogoutType
     * @param reason 原因说明
     */
    public void forceLogout(Long userId, Integer type, String reason){
        imSender.forceLogout(userId, type, reason);
    }

    /**
     * 发送系统消息（发送结果通过MessageListener接收）
     *
     * @param message 私有消息
     */
    public<T> void sendSystemMessage(IMSystemMessage<T> message){
        imSender.sendSystemMessage(message);
    }


    /**
     * 发送私聊消息（发送结果通过MessageListener接收）
     *
     * @param message 私有消息
     */
    public<T> void sendPrivateMessage(IMPrivateMessage<T> message){
        imSender.sendPrivateMessage(message);
    }

    /**
     * P4-04 / P4-06 按网关节点及多端同步独立发送私聊消息并返回投递明细。
     */
    public <T> PrivateDispatchReport sendPrivateMessageWithReport(IMPrivateMessage<T> message) {
        return imSender.sendPrivateMessageWithReport(message);
    }

    /**
     * P4-04 / P4-06 针对待补偿终端重新查询在线网关并投递（离线 App 自动回调离线推送）。
     */
    public <T> PrivateDispatchReport sendPrivateTargetsWithReport(IMUserInfo sender,
                                                                  List<IMUserInfo> recvTargets,
                                                                  List<IMUserInfo> selfTargets,
                                                                  Boolean sendResult,
                                                                  T data,
                                                                  String routeKey) {
        return imSender.sendPrivateTargetsWithReport(sender, recvTargets, selfTargets, sendResult, data, routeKey);
    }


    /**
     * 批量发送私聊消息（发送结果通过MessageListener接收）
     *
     * @param message 私有消息
     */
    public<T> void sendBatchPrivateMessage(IMBatchPrivateMessage<T> message){
        imSender.sendBatchPrivateMessage(message);
    }

    /**
     * 发送群聊消息（发送结果通过MessageListener接收）
     *
     * @param message 群聊消息
     */
    public<T> void sendGroupMessage(IMGroupMessage<T> message){
        imSender.sendGroupMessage(message);
    }

    /**
     * P3-10 按节点独立发送群聊消息并返回各节点投递明细，用于失败节点补偿与在线分布估算。
     */
    public <T> GroupDispatchReport sendGroupMessageWithReport(IMGroupMessage<T> message) {
        return imSender.sendGroupMessageWithReport(message);
    }

    /**
     * P3-10 仅向指定失败网关节点补偿重发群消息。
     */
    public <T> void pushGroupMessageToServer(Integer serverId, IMUserInfo sender, List<IMUserInfo> receivers,
                                             Boolean sendResult, T data, String routeKey) {
        imSender.pushGroupMessageToServer(serverId, sender, receivers, sendResult, data, routeKey);
    }




}
