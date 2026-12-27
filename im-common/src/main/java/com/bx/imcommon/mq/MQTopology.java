package com.bx.imcommon.mq;

import com.bx.imcommon.contant.IMRedisKey;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps logical queue names to Kafka-compatible topic names and partition counts.
 *
 * <p>P2 evolution: once client-side seqNo reordering is in place, node queues ({@code <queue>:<serverId>})
 * no longer need to be restricted to 1 partition. They now scale across {@code im.kafka.node-partitions}
 * partitions keyed by conversation/group id so each im-server can consume and fan out in parallel, while
 * preserving per-conversation partition locality. Setting {@code im.kafka.node-partitions=1} restores the
 * legacy single-partition topology.
 */
@Component
public class MQTopology {
    private static final List<String> NODE_QUEUES = List.of(IMRedisKey.IM_MESSAGE_PRIVATE_QUEUE,
            IMRedisKey.IM_MESSAGE_GROUP_QUEUE, IMRedisKey.IM_MESSAGE_SYSTEM_QUEUE,
            IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE);
    private static final String DLQ_SUFFIX = ".dlq";

    private final KafkaAdmin admin;
    private final short replicationFactor;
    private final int nodePartitions;
    private final int sharedPartitions;
    private final Set<String> declared = ConcurrentHashMap.newKeySet();

    public MQTopology(KafkaAdmin admin, short replicationFactor, int sharedPartitions) {
        this(admin, replicationFactor, 4, sharedPartitions);
    }

    @Autowired
    public MQTopology(KafkaAdmin admin,
                      @Value("${im.kafka.replication-factor:1}") short replicationFactor,
                      @Value("${im.kafka.node-partitions:4}") int nodePartitions,
                      @Value("${im.kafka.shared-partitions:4}") int sharedPartitions) {
        this.admin = admin;
        this.replicationFactor = replicationFactor;
        this.nodePartitions = Math.max(1, nodePartitions);
        this.sharedPartitions = Math.max(1, sharedPartitions);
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

    public int partitionsFor(String queue) {
        return isNodeQueue(queue) ? nodePartitions : sharedPartitions;
    }

    public int getNodePartitions() {
        return nodePartitions;
    }

    public int getSharedPartitions() {
        return sharedPartitions;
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
            int partitions = partitionsFor(queue);
            // The DLQ must have as many partitions as the source: the recoverer keeps the record's partition.
            admin.createOrModifyTopics(new NewTopic(topic, partitions, replicationFactor),
                    new NewTopic(dlqTopic(topic), partitions, replicationFactor));
            declared.add(topic);
        }
    }
}
