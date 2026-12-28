package com.bx.imserver.netty;

import com.bx.imserver.constant.ChannelAttrKey;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public class UserChannelCtxMap {

    private static final AttributeKey<String> CONN_GEN_ATTR = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);

    /**
     *  维护userId和ctx的关联关系，格式:Map<userId,map<terminal，ctx>>
     */
    private static Map<Long, Map<Integer, ChannelHandlerContext>> channelMap = new ConcurrentHashMap();

    public record PutResult(boolean installed, ChannelHandlerContext replaced) {
    }

    public static void addChannelCtx(Long userId, Integer channel, ChannelHandlerContext ctx) {
        channelMap.computeIfAbsent(userId, key -> new ConcurrentHashMap()).put(channel, ctx);
    }

    /**
     * P4-FIX3-02(P1-03)：按 v3 单调序号原子安装本地 Channel 映射，防止同网关并发登录时较早序号覆盖较新连接。
     */
    public static PutResult putChannelCtxIfNewer(Long userId, Integer terminal, ChannelHandlerContext newCtx, long newConnSeq) {
        Map<Integer, ChannelHandlerContext> userChannelMap =
                channelMap.computeIfAbsent(userId, key -> new ConcurrentHashMap<>());
        AtomicBoolean installed = new AtomicBoolean(false);
        AtomicReference<ChannelHandlerContext> replaced = new AtomicReference<>(null);
        userChannelMap.compute(terminal, (k, existing) -> {
            if (existing == null || existing == newCtx) {
                installed.set(true);
                return newCtx;
            }
            String existingGen = existing.channel().attr(CONN_GEN_ATTR).get();
            long existingSeq = ConnectionRoutingScript.parseV3Seq(existingGen);
            if (existingSeq > 0 && newConnSeq > 0 && newConnSeq < existingSeq) {
                installed.set(false);
                return existing;
            }
            replaced.set(existing);
            installed.set(true);
            return newCtx;
        });
        return new PutResult(installed.get(), replaced.get());
    }

    public static void removeChannelCtx(Long userId, Integer terminal) {
        if (userId != null && terminal != null && channelMap.containsKey(userId)) {
            Map<Integer, ChannelHandlerContext> userChannelMap = channelMap.get(userId);
            userChannelMap.remove(terminal);
            if (userChannelMap.isEmpty()) {
                channelMap.remove(userId, userChannelMap);
            }
        }
    }

    /**
     * P4-FIX3-02(P1-03)：按 ChannelHandlerContext 实例条件移除，防止旧连接断连误删同网关已替换的新连接。
     */
    public static boolean removeChannelCtx(Long userId, Integer terminal, ChannelHandlerContext expectedCtx) {
        if (userId == null || terminal == null || expectedCtx == null) {
            return false;
        }
        Map<Integer, ChannelHandlerContext> userChannelMap = channelMap.get(userId);
        if (userChannelMap == null) {
            return false;
        }
        boolean removed = userChannelMap.remove(terminal, expectedCtx);
        if (removed && userChannelMap.isEmpty()) {
            channelMap.remove(userId, userChannelMap);
        }
        return removed;
    }

    public static ChannelHandlerContext getChannelCtx(Long userId, Integer terminal) {
        if (userId != null && terminal != null && channelMap.containsKey(userId)) {
            Map<Integer, ChannelHandlerContext> userChannelMap = channelMap.get(userId);
            if (userChannelMap.containsKey(terminal)) {
                return userChannelMap.get(terminal);
            }
        }
        return null;
    }

    public static Map<Integer, ChannelHandlerContext> getChannelCtx(Long userId) {
        if (userId == null) {
            return null;
        }
        return channelMap.get(userId);
    }

}
