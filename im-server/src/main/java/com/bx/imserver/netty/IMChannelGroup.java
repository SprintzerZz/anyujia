package com.bx.imserver.netty;

import io.netty.channel.Channel;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;

import java.util.ArrayList;
import java.util.List;

/**
 * 本节点的全部连接,包括尚未登录的。UserChannelCtxMap 只记录已登录的连接,下线时需要关闭所有连接。
 * Channel 关闭后会自动从组中移除。
 */
public final class IMChannelGroup {

    private static final ChannelGroup CHANNELS = new DefaultChannelGroup("im-channels", GlobalEventExecutor.INSTANCE);

    private IMChannelGroup() {
    }

    public static void add(Channel channel) {
        CHANNELS.add(channel);
    }

    public static int size() {
        return CHANNELS.size();
    }

    public static List<Channel> snapshot() {
        return new ArrayList<>(CHANNELS);
    }
}
