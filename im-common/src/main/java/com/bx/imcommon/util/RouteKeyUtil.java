package com.bx.imcommon.util;

/**
 * 统一构造 Kafka 分区路由键与 MQPublisher 线程分片键，保证同一会话（私聊/群聊）的普通消息、
 * 撤回、已读回执、超时补推、业务卡片及发送方多端同步始终路由到同一发布线程与同一分区。
 */
public final class RouteKeyUtil {

    private RouteKeyUtil() {
    }

    /**
     * 私聊会话路由键，沿用现有普通私聊下划线格式：{@code p:{minId}_{maxId}}。
     */
    public static String privateRouteKey(Long userId1, Long userId2) {
        if (userId1 == null && userId2 == null) {
            return null;
        }
        if (userId1 == null) {
            return "u:" + userId2;
        }
        if (userId2 == null) {
            return "u:" + userId1;
        }
        long min = Math.min(userId1, userId2);
        long max = Math.max(userId1, userId2);
        return "p:" + min + "_" + max;
    }

    /**
     * 基于规范化会话键（{@code {minId}_{maxId}}）构造私聊路由键。
     */
    public static String privateRouteKeyFromConvKey(String convKey) {
        if (convKey == null || convKey.isBlank()) {
            return null;
        }
        return convKey.startsWith("p:") ? convKey : ("p:" + convKey);
    }

    /**
     * 群聊会话路由键：{@code g:{groupId}}。
     */
    public static String groupRouteKey(Long groupId) {
        return groupId == null ? null : ("g:" + groupId);
    }
}
