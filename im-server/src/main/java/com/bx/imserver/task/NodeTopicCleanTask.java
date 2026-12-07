package com.bx.imserver.task;

import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.mq.MQTopology;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imserver.netty.IMServerGroup;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Every restart gives an im-server a new id and therefore new node topics. This task deletes the topics
 * and consumer groups of nodes whose heartbeat has been missing for longer than a user's online key can
 * still route messages to them.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NodeTopicCleanTask {

    private static final long GRACE_MILLIS = TimeUnit.SECONDS.toMillis(IMConstant.ONLINE_TIMEOUT_SECOND + 300);
    private static final long LOCK_SECONDS = 240;

    private final KafkaAdmin kafkaAdmin;
    private final MQTopology topology;
    private final RedisMQTemplate redisMQTemplate;

    @Scheduled(initialDelay = 1, fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    public void clean() {
        Long selfId = IMServerGroup.serverId;
        if (selfId <= 0) {
            return;
        }
        Boolean locked = redisMQTemplate.opsForValue()
                .setIfAbsent(IMRedisKey.IM_LOCK_NODE_TOPIC_CLEAN, selfId, LOCK_SECONDS, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(locked)) {
            return;
        }
        try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
            Set<String> topics = admin.listTopics().names().get(30, TimeUnit.SECONDS);
            Map<Long, List<String>> nodeTopics = new HashMap<>();
            for (String topic : topics) {
                Long nodeId = topology.nodeIdOf(topic);
                if (nodeId != null && !nodeId.equals(selfId)) {
                    nodeTopics.computeIfAbsent(nodeId, id -> new ArrayList<>()).add(topic);
                }
            }
            long now = System.currentTimeMillis();
            for (Map.Entry<Long, List<String>> entry : nodeTopics.entrySet()) {
                cleanNode(admin, entry.getKey(), entry.getValue(), now);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("清理下线节点 topic 失败", e);
        } finally {
            redisMQTemplate.delete(IMRedisKey.IM_LOCK_NODE_TOPIC_CLEAN);
        }
    }

    private void cleanNode(Admin admin, Long nodeId, List<String> topics, long now) throws Exception {
        String field = nodeId.toString();
        if (Boolean.TRUE.equals(redisMQTemplate.hasKey(IMRedisKey.serverAliveKey(nodeId)))) {
            redisMQTemplate.opsForHash().delete(IMRedisKey.IM_SERVER_DEAD_SINCE, field);
            return;
        }
        Object deadSince = redisMQTemplate.opsForHash().get(IMRedisKey.IM_SERVER_DEAD_SINCE, field);
        if (deadSince == null) {
            redisMQTemplate.opsForHash().put(IMRedisKey.IM_SERVER_DEAD_SINCE, field, now);
            return;
        }
        if (now - ((Number) deadSince).longValue() < GRACE_MILLIS) {
            return;
        }
        admin.deleteTopics(topics).all().get(30, TimeUnit.SECONDS);
        List<String> groups = topics.stream().filter(t -> topology.nodeIdOf(t) != null && !t.endsWith(".dlq"))
                .map(topology::groupId).toList();
        admin.deleteConsumerGroups(groups).deletedGroups().forEach((group, future) -> {
            try {
                future.get(30, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                if (!(e.getCause() instanceof GroupIdNotFoundException)) {
                    log.warn("删除消费组失败, group:{}", group, e.getCause());
                }
            } catch (Exception e) {
                log.warn("删除消费组失败, group:{}", group, e);
            }
        });
        redisMQTemplate.opsForHash().delete(IMRedisKey.IM_SERVER_DEAD_SINCE, field);
        log.info("已清理下线节点 topic, serverId:{}, topics:{}", nodeId, topics);
    }
}
