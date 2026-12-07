package com.bx.implatform.listener;

import com.bx.imclient.listener.DeliveryAckListener;
import com.bx.imcommon.model.IMDeliveryAck;
import com.bx.implatform.service.impl.PrivateMessageBatchStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
            batchStore.markDeliveredByReceiver(idsByUser);
            log.debug("客户端送达回执,用户数:{}", idsByUser.size());
        }
    }
}
