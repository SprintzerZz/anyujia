package com.bx.implatform.listener;

import com.bx.imclient.listener.DeliveryAckListener;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.implatform.service.impl.DeliveryAckTracker;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 客户端送达回执：把发给该用户的消息标记为已送达
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrivateMessageDeliveryAckListener implements DeliveryAckListener {

    private final PrivateMessageBatchStore batchStore;

    @Autowired(required = false)
    private DeliveryAckTracker ackTracker;

    void setAckTracker(DeliveryAckTracker ackTracker) {
        this.ackTracker = ackTracker;
    }

    @Override
    public void process(List<IMDeliveryAck> acks) {
        Map<Long, Set<Long>> idsByUser = new LinkedHashMap<>();
        for (IMDeliveryAck ack : acks) {
            if (Objects.isNull(ack.getUserId()) || ack.getIds() == null || ack.getIds().isEmpty()) {
                continue;
            }
            idsByUser.computeIfAbsent(ack.getUserId(), k -> new LinkedHashSet<>()).addAll(ack.getIds());
        }
        idsByUser.values().forEach(ids -> ids.remove(null));
        idsByUser.values().removeIf(Set::isEmpty);
        if (!idsByUser.isEmpty()) {
            // DB 侧保持消息级已送达状态
            batchStore.markDeliveredByReceiver(idsByUser);
            // P4-07 Redis 侧仅清理本次回执所属终端的待确认任务，Web ACK 绝不清理 App 等待任务
            if (ackTracker != null) {
                ackTracker.acknowledgeBatch(acks);
            }
            log.debug("客户端送达回执,用户数:{}", idsByUser.size());
        }
    }
}
