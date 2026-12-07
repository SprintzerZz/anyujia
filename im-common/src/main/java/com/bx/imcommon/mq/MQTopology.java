package com.bx.imcommon.mq;

import com.bx.imcommon.contant.IMRedisKey;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps the existing logical queue names to Kafka-compatible topic names.
 * Node queues ({@code <queue>:<serverId>}) are consumed by exactly one im-server and keep a single partition
 * for ordering; they are created by the owning node before it accepts connections. Shared queues are consumed
 * by every instance of a service and get several partitions so the instances can share the load.
 */
@Component
public class MQTopology {
    private static final List<String> NODE_QUEUES = List.of(IMRedisKey.IM_MESSAGE_PRIVATE_QUEUE,
            IMRedisKey.IM_MESSAGE_GROUP_QUEUE, IMRedisKey.IM_MESSAGE_SYSTEM_QUEUE,
            IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE);
    private static final String DLQ_SUFFIX = ".dlq";

    private final KafkaAdmin admin;
    private final short replicationFactor;
    private final int sharedPartitions;
    private final Set<String> declared = ConcurrentHashMap.newKeySet();

    public MQTopology(KafkaAdmin admin,
                      @Value("${im.kafka.replication-factor:1}") short replicationFactor,
                      @Value("${im.kafka.shared-partitions:4}") int sharedPartitions) {
        this.admin = admin;
        this.replicationFactor = replicationFactor;
        this.sharedPartitions = sharedPartitions;
    }

    public String topicName(String queue) {
        return queue.replace(':', '.');
    }

    public String dlqTopic(String topic) {
        return topic + DLQ_SUFFIX;
    }

    public String groupId(String topic) {
        return "box-im." + topic;
    }

    public boolean isNodeQueue(String queue) {
        return NODE_QUEUES.stream().anyMatch(q -> queue.startsWith(q + ":"));
    }

    public void ensureNodeTopics(long serverId) {
        NODE_QUEUES.forEach(queue -> ensureTopic(queue + ":" + serverId));
    }

    /** Returns the server id of a node topic or its DLQ, or null for any other topic. */
    public Long nodeIdOf(String topic) {
        String base = topic.endsWith(DLQ_SUFFIX) ? topic.substring(0, topic.length() - DLQ_SUFFIX.length()) : topic;
        for (String queue : NODE_QUEUES) {
            String prefix = topicName(queue) + ".";
            if (base.startsWith(prefix)) {
                String id = base.substring(prefix.length());
                if (!id.isEmpty() && id.chars().allMatch(Character::isDigit)) {
                    return Long.valueOf(id);
                }
            }
        }
        return null;
    }

    public void ensureTopic(String queue) {
        String topic = topicName(queue);
        if (declared.contains(topic)) {
            return;
        }
        synchronized (declared) {
            if (declared.contains(topic)) {
                return;
            }
            int partitions = isNodeQueue(queue) ? 1 : sharedPartitions;
            // The DLQ must have as many partitions as the source: the recoverer keeps the record's partition.
            admin.createOrModifyTopics(new NewTopic(topic, partitions, replicationFactor),
                    new NewTopic(dlqTopic(topic), partitions, replicationFactor));
            declared.add(topic);
        }
    }
}
