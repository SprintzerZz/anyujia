package com.bx.implatform.contant;

public final class RedisKey {

    /** 等待批量写入的私聊消息内容及顺序索引。 */
    public static final String IM_PRIVATE_MESSAGE_PENDING = "im:message:private:pending";
    public static final String IM_PRIVATE_MESSAGE_PENDING_IDS = "im:message:private:pending:ids";
    public static final String IM_LOCK_PRIVATE_MESSAGE_BATCH = "im:lock:message:private:batch";
    public static final String IM_PRIVATE_MESSAGE_ID_COUNTER = "im:message:private:id:counter";
    public static final String IM_LOCK_PRIVATE_MESSAGE_ID_INIT = "im:lock:message:private:id:init";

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
     * 等待客户端送达回执的私聊消息（zset: member=msgId:userId:terminal:attempt, score=超时时间戳）
     */
    public static final String IM_DELIVERY_ACK_WAIT = "im:message:private:ack:wait";

    /**
     * 私聊消息按终端的补推次数
     */
    public static final String IM_DELIVERY_ACK_RETRY = "im:message:private:ack:retry";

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
