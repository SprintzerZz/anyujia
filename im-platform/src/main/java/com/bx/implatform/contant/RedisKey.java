package com.bx.implatform.contant;

public final class RedisKey {

    /** 等待批量写入的私聊消息内容及顺序索引。 */
    public static final String IM_PRIVATE_MESSAGE_PENDING = "im:message:private:pending";
    public static final String IM_PRIVATE_MESSAGE_PENDING_IDS = "im:message:private:pending:ids";
    public static final String IM_LOCK_PRIVATE_MESSAGE_BATCH = "im:lock:message:private:batch";
    public static final String IM_PRIVATE_MESSAGE_ID_COUNTER = "im:message:private:id:counter";
    public static final String IM_LOCK_PRIVATE_MESSAGE_ID_INIT = "im:lock:message:private:id:init";
    /** P4-04 私聊消息发送幂等映射（key = im:message:private:idemp:{convKey}:{sendId}:{localId}） */
    public static final String IM_PRIVATE_MESSAGE_IDEMPOTENCY = "im:message:private:idemp";
    /** P4-03 私聊按会话方向未落库消息最小 ID 索引前缀（zset: im:message:private:pending:dir:{sendId}:{recvId}） */
    public static final String IM_PRIVATE_MESSAGE_PENDING_DIR = "im:message:private:pending:dir";
    /** P4-FIX-03 & P4-FIX3-04 & P4-FIX4-04 私聊待落库消息独立方向/序号元数据、localId 身份索引、回填进度、索引版本、分方向缺口与健康快照 */
    public static final String IM_PRIVATE_MESSAGE_PENDING_META = "im:message:private:pending:meta";
    public static final String IM_PRIVATE_MESSAGE_PENDING_LOCAL_ID = "im:message:private:pending:localid";
    public static final String IM_PRIVATE_MESSAGE_PENDING_BACKFILL_CURSOR = "im:message:private:pending:backfill:cursor";
    public static final String IM_PRIVATE_MESSAGE_PENDING_BACKFILL_ANOMALIES = "im:message:private:pending:backfill:anomalies";
    public static final String IM_PRIVATE_MESSAGE_PENDING_INDEX_HEALTH = "im:message:private:pending:index:health";
    public static final String IM_PRIVATE_MESSAGE_PENDING_INDEX_VERSION = "im:message:private:pending:index:ver";
    public static final String IM_PRIVATE_MESSAGE_PENDING_DIR_GAPS = "im:message:private:pending:index:dir_gaps";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_STATE = "im:message:private:pending:verify:state";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIR_GAPS_STAGING = "im:message:private:pending:verify:dir_gaps:staging";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_UNKNOWN_GAPS_STAGING = "im:message:private:pending:verify:unknown_gaps:staging";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY = "im:message:private:pending:verify:dirty";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_DIRTY_SEQ = "im:message:private:pending:verify:dirty:seq";
    public static final String IM_PRIVATE_MESSAGE_PENDING_VERIFY_EPOCH = "im:message:private:pending:verify:epoch";
    public static final String IM_LOCK_PRIVATE_MESSAGE_PENDING_HEALTH_CHECK = "im:lock:message:private:pending:health";
    /** P4-03 私聊毒消息隔离死信（hash: id -> dlqJson）、方向未修复 ID 集合、会话缺口序号集合与 localId 索引 */
    public static final String IM_PRIVATE_MESSAGE_DLQ = "im:message:private:dlq";
    public static final String IM_PRIVATE_MESSAGE_DLQ_DIR = "im:message:private:dlq:dir";
    public static final String IM_PRIVATE_MESSAGE_DLQ_SEQ = "im:message:private:dlq:seq";
    public static final String IM_PRIVATE_MESSAGE_DLQ_LOCAL_ID = "im:message:private:dlq:localid";
    /** P4-04/07 私聊待投递任务独立载荷、调度队列、创建时间索引、租约、死信与撤回取消标记（与待落库暂存生命周期严格解耦） */
    public static final String IM_PRIVATE_DELIVERY_PAYLOAD = "im:message:private:delivery:payload";
    public static final String IM_PRIVATE_DELIVERY_ZSET = "im:message:private:delivery:zset";
    public static final String IM_PRIVATE_DELIVERY_CREATED = "im:message:private:delivery:created";
    public static final String IM_PRIVATE_DELIVERY_LEASE = "im:message:private:delivery:lease";
    public static final String IM_PRIVATE_DELIVERY_DLQ = "im:message:private:delivery:dlq";
    public static final String IM_PRIVATE_MESSAGE_RECALLED = "im:message:private:recalled";
    /** P1-R03 私聊撤回事件待恢复记录（状态更新前写入，确认撤回通知入队/可恢复后清理） */
    public static final String IM_PRIVATE_RECALL_PENDING = "im:message:private:recall:pending";
    public static final String IM_PRIVATE_RECALL_PENDING_ZSET = "im:message:private:recall:pending:zset";
    /** P4-07 & P2-R04 & P4-FIX3-03 & P4-FIX4-03 私聊终端级送达 ACK 独立 V2 等待队列、元数据、近期去重桶、历史确认表、迁移异常表与反向导出元数据 */
    public static final String IM_DELIVERY_ACK_WAIT_V2 = "im:message:private:ack:wait:v2";
    public static final String IM_DELIVERY_ACK_META = "im:message:private:ack:meta";
    public static final String IM_DELIVERY_ACK_RECENT = "im:message:private:ack:recent";
    public static final String IM_DELIVERY_ACK_ANOMALIES = "im:message:private:ack:v2:anomalies";
    /** P4-03 & P2-R03 私聊已读待刷库脏方向 Set、跨轮次 HSCAN 回填游标、多实例锁与回执聚合有界调度队列/待确认租约 */
    public static final String IM_PRIVATE_READED_DIRTY_SET = "im:readed:private:dirty:set";
    public static final String IM_PRIVATE_READED_DIRTY_BACKFILL_CURSOR = "im:readed:private:dirty:backfill:cursor";
    public static final String IM_LOCK_PRIVATE_READED_FLUSH = "im:lock:readed:private:flush";
    public static final String IM_PRIVATE_RECEIPT_PENDING = "im:readed:private:receipt:pending";
    public static final String IM_PRIVATE_RECEIPT_QUEUE = "im:readed:private:receipt:queue";
    public static final String IM_PRIVATE_RECEIPT_INFLIGHT = "im:readed:private:receipt:inflight";

    /** 等待批量写入的群聊消息内容及顺序索引。 */
    public static final String IM_GROUP_MESSAGE_PENDING = "im:message:group:pending";
    public static final String IM_GROUP_MESSAGE_PENDING_IDS = "im:message:group:pending:ids";
    public static final String IM_LOCK_GROUP_MESSAGE_BATCH = "im:lock:message:group:batch";
    public static final String IM_GROUP_MESSAGE_ID_COUNTER = "im:message:group:id:counter";
    public static final String IM_LOCK_GROUP_MESSAGE_ID_INIT = "im:lock:message:group:id:init";
    /** 群聊消息发送幂等映射（key = im:message:group:idemp:{groupId}:{sendId}:{localId}） */
    public static final String IM_GROUP_MESSAGE_IDEMPOTENCY = "im:message:group:idemp";

    /**
     *  用户状态 无值:空闲  1:正在忙
     */
    public static final String IM_USER_STATE = "im:user:state";

    /**
     * 私聊会话已读位置(已读最大id)
     */
    public static final String IM_PRIVATE_READED_POSITION = "im:readed:private:position";

    /**
     * 已读群聊消息位置(已读最大id)
     */
    public static final String IM_GROUP_READED_POSITION = "im:readed:group:position";

    /**
     * 私聊会话消息最大id
     */
    public static final String IM_PRIVATE_MESSAGE_MAX_ID = "im:message:private:max_id";

    /**
     * 群聊会话消息最大id
     */
    public static final String IM_GROUP_MESSAGE_MAX_ID = "im:message:group:max_id";

    /**
     * 私聊会话消息最大序列号
     */
    public static final String IM_PRIVATE_MESSAGE_MAX_SEQ = "im:message:private:max_seq";

    /**
     * 群聊离线消息时间窗口对应的 id 下界（窗口外最后一条消息 id）
     */
    public static final String IM_GROUP_OFFLINE_TIME_MIN_ID = "im:message:group:offline:time_bound_id";

    /**
     * 私聊离线消息时间窗口对应的 id 下界（窗口外最后一条消息 id）
     */
    public static final String IM_PRIVATE_OFFLINE_TIME_MIN_ID = "im:message:private:offline:time_bound_id";

    /**
     * 群聊会话消息最大id
     */
    public static final String IM_GROUP_MESSAGE_MAX_SEQ = "im:message:group:max_seq";

    /**
     * 分布式锁-保存私聊会话消息
     */
    public static final String IM_LOCK_PRIVATE_MESSAGE_SAVE = "im:lock:message:private:save";


    /**
     * 分布式锁-私聊会话消息最大序列号
     */
    public static final String IM_LOCK_PRIVATE_MESSAGE_MAX_SEQ = "im:lock:message:private:max_seq";

    /**
     * 分布式锁-群聊会话消息最大序列号
     */
    public static final String IM_LOCK_GROUP_MESSAGE_MAX_SEQ = "im:lock:message:group:max_seq";


    /**
     * 分布式锁-保存群聊会话消息
     */
    public static final String IM_LOCK_GROUP_MESSAGE_SAVE = "im:lock:message:group:save";

    /**
     * webrtc 单人通话
     */
    public static final String IM_WEBRTC_PRIVATE_SESSION = "im:webrtc:private:session";

    /**
     * 用户被封禁消息队列
     */
    public static final String IM_QUEUE_USER_BANNED = "im:queue:user:banned";

    /**
     * 群聊被封禁消息队列
     */
    public static final String IM_QUEUE_GROUP_BANNED = "im:queue:group:banned";

    /**
     * 群聊解封消息队列
     */
    public static final String IM_QUEUE_GROUP_UNBAN = "im:queue:group:unban";


    /**
     * 缓存是否好友：bool
     */
    public static final String IM_CACHE_FRIEND = "im:cache:friend";
    /**
     * 缓存群聊信息
     */
    public static final String IM_CACHE_GROUP =  "im:cache:group";
    /**
     * 缓存群聊成员id
     */
    public static final String IM_CACHE_GROUP_MEMBER_ID = "im:cache:group_member_ids";

    /**
     * 缓存消息删除记录
     */
    public static final String IM_CACHE_MESSAGE_DELETION = "im:cache:message:deletion";
    /**
     * 重复提交
     */
    public static final String IM_REPEAT_SUBMIT = "im:repeat:submit";

    /**
     * 分布式锁-添加好友
     */
    public static final String IM_LOCK_FRIEND_ADD =  "im:lock:friend:add";

    /**
     * 分布式锁-进入群聊
     */
    public static final String IM_LOCK_GROUP_ENTER =  "im:lock:group:enter";


    /**
     * 分布式锁-清理过期文件
     */
    public static final String IM_LOCK_FILE_TASK =  "im:lock:task:file";

    /**
     * 分布式锁-消息冷热归档
     */
    public static final String IM_LOCK_MESSAGE_ARCHIVE_TASK = "im:lock:task:message_archive";

    /**
     * 群成员最大版本号
     */
    public static final String IM_GROUP_MEMBER_MAX_VERSION = "im:group:member:max_version";


    /**
     * 离线推送幂等标记
     */
    public static final String IM_PUSH_DEDUP = "im:push:dedup";

    /**
     * 离线推送频控（同一用户同一会话）
     */
    public static final String IM_PUSH_THROTTLE = "im:push:throttle";

    /**
     * 缓存用户黑名单（set，含占位成员 -1 表示已加载）
     */
    public static final String IM_CACHE_BLACKLIST = "im:cache:blacklist";

    /**
     * 滑动窗口限流
     */
    public static final String IM_RATE_LIMIT = "im:rate:limit";

    /**
     * P3-09 基于扇出成本的共享令牌桶限流前缀（group / node / global）
     */
    public static final String IM_FANOUT_RATE_LIMIT = "im:rate:fanout";

    /**
     * P3-08 网关节点实时负载快照（im:server:load:{serverId}）
     */
    public static final String IM_SERVER_LOAD_PREFIX = "im:server:load";

    /**
     * P3-10 群消息部分节点 Kafka 投递失败补偿队列（Hash 内容 + ZSet 下次重试时间戳）
     */
    public static final String IM_GROUP_DELIVERY_RETRY_HASH = "im:message:group:delivery:retry";
    public static final String IM_GROUP_DELIVERY_RETRY_ZSET = "im:message:group:delivery:retry:zset";
    public static final String IM_LOCK_GROUP_DELIVERY_RETRY = "im:lock:message:group:delivery:retry";

    /**
     * 好友信息最大版本号
     */
    public static final String IM_FRIEND_MAX_VERSION = "im:friend:max_version";

    /**
     * 私聊已读待异步刷库脏集合（hash: field=sendId:recvId, value=minOldId:maxNewId）
     */
    public static final String IM_PRIVATE_READED_DIRTY = "im:readed:private:dirty";

    /**
     * 群聊已读待异步落库脏集合（set: member=groupId:userId）
     */
    public static final String IM_GROUP_READED_DIRTY = "im:readed:group:dirty";

    /**
     * 群聊已读位置已从数据库加载标记（避免空群穿透查库）
     */
    public static final String IM_GROUP_READED_LOADED = "im:readed:group:loaded";

    /**
     * 群聊回执待合并推送队列（hash: field=groupId, value=minOldId:maxNewId）
     */
    public static final String IM_GROUP_RECEIPT_PENDING = "im:readed:group:receipt:pending";

}
