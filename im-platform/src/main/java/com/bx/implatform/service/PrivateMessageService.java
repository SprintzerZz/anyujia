package com.bx.implatform.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.bx.implatform.dto.ChatDeleteDTO;
import com.bx.implatform.dto.MessageDeleteDTO;
import com.bx.implatform.dto.PrivateMessageDTO;
import com.bx.implatform.dto.PrivateMessageHistoryDTO;
import com.bx.implatform.dto.PrivateMessageSyncDTO;
import com.bx.implatform.entity.PrivateMessage;
import com.bx.implatform.vo.MessageSyncVO;
import com.bx.implatform.vo.PrivateMessageVO;

import java.util.List;
import java.util.Map;

public interface PrivateMessageService extends IService<PrivateMessage> {

    /**
     * 发送私聊消息(高并发接口，查询mysql接口都要进行缓存)
     *
     * @param dto 私聊消息
     * @return 消息id
     */
    PrivateMessageVO sendMessage(PrivateMessageDTO dto);


    /**
     * 撤回消息
     *
     * @param id 消息id
     */
    PrivateMessageVO recallMessage(Long id);


    /**
     * 拉取离线消息，只能拉取最近1个月的消息
     *
     * @param minId 消息起始id
     */
    List<PrivateMessageVO> loadOfflineMessage(Long minId);


    /**
     * 消息已读,将整个会话的消息都置为已读状态
     *
     * @param friendId 好友id
     * @param messageId 消息id
     */
    void readedMessage(Long friendId,Long messageId);

    /**
     *  获取某个会话中已读消息的最大id
     *
     * @param sendId 发送方id
     * @param recvId 接受方id
     */
    Long getMaxReadedId(Long sendId,Long recvId);


    /**
     * 保存消息
     * @param message
     */
    void saveMessage(PrivateMessage message);

    /**
     * P1-08 & P2-R02 原子完成私聊消息幂等判重、发号、暂存与幂等键登记（覆盖 Redis 幂等缓存过期后的暂存/主表/归档回查防重）。
     *
     * @return {@code true} 表示本次新建分配成功；{@code false} 表示消息已存在（已回填原 ID/seqNo，未分配新号）
     */
    boolean saveMessageIdempotent(PrivateMessage message, String idempKey, long ttlSeconds);

    /**
     * P2-R02 跨 Redis 暂存、MySQL 主表与归档表按 (convKey, sendId, localId) 回查既有消息。
     */
    default PrivateMessage findExistingByLocalId(String convKey, Long sendId, Long recvId, String localId) {
        return null;
    }

    /**
     * P4-FIX3-04(P2-02 & P2-03) 统一三态长期幂等回查（区分命中、确定不存在和查询失败），
     * 覆盖 Pending、未解决 DLQ、MySQL 主表与归档表，并核实会话、发送者与消息类型。
     */
    default com.bx.implatform.service.impl.PrivateMessageBatchStore.ExistingMessageLookupResult lookupExistingByLocalId(
            String convKey, Long sendId, Long recvId, String localId, Integer expectedType) {
        PrivateMessage existing = findExistingByLocalId(convKey, sendId, recvId, localId);
        if (existing != null && existing.getId() != null) {
            return com.bx.implatform.service.impl.PrivateMessageBatchStore.ExistingMessageLookupResult.found(existing, false);
        }
        return com.bx.implatform.service.impl.PrivateMessageBatchStore.ExistingMessageLookupResult.notFound();
    }

    /**
     * 删除消息
     * @param dto
     */
    void deleteMessage(MessageDeleteDTO dto);

    /**
     * 删除会话
     * @param dto dto
     */
    void deleteChat(ChatDeleteDTO dto);

    /**
     * 加载历史消息
     * @param dto
     */
    List<PrivateMessageVO>  loadHistoryMessage(PrivateMessageHistoryDTO dto);

    /**
     * 按序号缺口补拉私聊消息，返回可见消息、服务端确认的可跳过区间及有效同步起点
     */
    MessageSyncVO<PrivateMessageVO> syncMessages(PrivateMessageSyncDTO dto);

    /**
     * 批量查询当前用户与指定好友会话的服务端最大序号（用于尾部消息校验）
     */
    Map<Long, Long> findMaxSeqNos(List<Long> friendIds);
}
