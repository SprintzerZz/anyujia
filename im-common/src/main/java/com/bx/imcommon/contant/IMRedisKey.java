package com.bx.imcommon.contant;

public final class IMRedisKey {


    /**
     * im-server最大id,从0开始递增
     */
    public static final String  IM_MAX_SERVER_ID = "im:max_server_id";
    /**
     * im-server 存活标记，节点定时续期；缺失说明节点已下线
     */
    public static final String IM_SERVER_ALIVE = "im:server:alive";
    public static final long IM_SERVER_ALIVE_TTL_SECOND = 60;
    public static final long IM_SERVER_ALIVE_RENEW_SECOND = 20;
    /**
     * 首次发现节点下线的时间（hash: serverId -> 毫秒时间戳），用于延迟清理其 Kafka topic
     */
    public static final String IM_SERVER_DEAD_SINCE = "im:server:dead_since";
    public static final String IM_LOCK_NODE_TOPIC_CLEAN = "im:lock:node_topic_clean";

    public static String serverAliveKey(Long serverId) {
        return String.join(":", IM_SERVER_ALIVE, serverId.toString());
    }
    /**
     * 用户ID所连接的IM-server的ID
     */
    public static final String  IM_USER_SERVER_ID = "im:user:server_id";

    /**
     * 同用户多终端共 slot，保证单用户查询在线不会分发到多个节点，提升性能
     */
    public static String userServerIdKey(Long userId, Integer terminal) {
        return String.join(":", IM_USER_SERVER_ID, "{" + userId + "}", terminal.toString());
    }

    /**
     * P1-R06 跨网关单调递增的连接代次计数器与当前权威活跃连接标识（与 userServerIdKey 共 slot）
     */
    public static final String IM_USER_CONN_SEQ = "im:user:conn_seq";
    public static final String IM_USER_CONN_GEN = "im:user:conn_gen";

    public static String userConnSeqKey(Long userId, Integer terminal) {
        return String.join(":", IM_USER_CONN_SEQ, "{" + userId + "}", terminal.toString());
    }

    public static String userConnGenKey(Long userId, Integer terminal) {
        return String.join(":", IM_USER_CONN_GEN, "{" + userId + "}", terminal.toString());
    }

    /**
     * 系统消息队列
     */
    public static final String IM_MESSAGE_SYSTEM_QUEUE = "im:message:system";
    /**
     * 私聊消息队列
     */
    public static final String IM_MESSAGE_PRIVATE_QUEUE = "im:message:private";
    /**
     * 群聊消息队列
     */
    public static final String IM_MESSAGE_GROUP_QUEUE = "im:message:group";

    /**
     * 系统消息发送结果队列
     */
    public static final String IM_RESULT_SYSTEM_QUEUE = "im:result:system";
    /**
     * 私聊消息发送结果队列
     */
    public static final String IM_RESULT_PRIVATE_QUEUE = "im:result:private";
    /**
     * 群聊消息发送结果队列
     */
    public static final String IM_RESULT_GROUP_QUEUE = "im:result:group";

    /**
     * 客户端送达回执队列（im-server -> 业务层）
     */
    public static final String IM_MESSAGE_DELIVERY_ACK_QUEUE = "im:message:delivery_ack";

    /**
     * 用户事件队列
     */
    public static final String IM_USER_EVENT_QUEUE = "im:user:event";

    /**
     * 强制用户退出队列
     */
    public static final String IM_USER_FORCE_LOGOUT_QUEUE = "im:user:force_logout";

    /**
     * 用户拒绝访问标记（封禁/注销等，鉴权与 WS 登录拦截用）
     * value 为 {@link com.bx.imcommon.enums.IMForceLogoutType} 的 code
     */
    public static final String IM_USER_DENIED = "im:user:denied";

}
