package com.bx.imserver.netty.ws;

import com.bx.imserver.netty.IMChannelHandler;
import com.bx.imserver.netty.IMServer;
import com.bx.imserver.netty.push.GroupPushProperties;
import com.bx.imserver.netty.ws.endecode.MessageProtocolDecoder;
import com.bx.imserver.netty.ws.endecode.MessageProtocolEncoder;
import cn.hutool.core.util.StrUtil;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollEventLoopGroup;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * WS服务器,用于连接网页的客户端,协议格式: 直接IMSendInfo的JSON序列化
 *
 * @author Blue
 * @date 2022-11-20
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "websocket", value = "enable", havingValue = "true", matchIfMissing = false)
public class WebSocketServer implements IMServer {

    @Value("${websocket.port}")
    private int port;

    /**
     * 额外监听端口(逗号分隔)。单个客户端 IP 到同一 ip:port 最多约 6 万条连接，
     * 压测机 IP 有限时可通过多端口突破该限制
     */
    @Value("${websocket.extra-ports:}")
    private String extraPorts;

    /** 对照实验开关（默认 true 使用 Epoll；设为 false 时强制回退 NIO） */
    @Value("${websocket.use-epoll:true}")
    private boolean useEpollConfig = true;

    /** 对照实验开关（默认 true 复用 @Sharable 编解码与处理器；设为 false 时按连接新建） */
    @Value("${websocket.share-codec:true}")
    private boolean shareCodec = true;

    /** 对照实验开关（默认 false 复用全局 ObjectMapper；设为 true 时还原每帧 new ObjectMapper） */
    @Value("${websocket.fresh-mapper-per-frame:false}")
    private boolean freshMapperPerFrame = false;

    @Autowired(required = false)
    private GroupPushProperties pushProperties;

    private volatile boolean ready = false;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workGroup;
    private final List<Channel> serverChannels = new CopyOnWriteArrayList<>();
    private final MessageProtocolEncoder messageProtocolEncoder = new MessageProtocolEncoder();
    private final MessageProtocolDecoder messageProtocolDecoder = new MessageProtocolDecoder();
    private final IMChannelHandler imChannelHandler = new IMChannelHandler();


    @Override
    public boolean isReady() {
        return ready;
    }

    @Override
    public void start() {
        com.bx.imserver.netty.EncodedSendInfo.FRESH_MAPPER_PER_FRAME = freshMapperPerFrame;
        ServerBootstrap bootstrap = new ServerBootstrap();
        boolean useEpoll = useEpollConfig && Epoll.isAvailable();
        bossGroup = useEpoll ? new EpollEventLoopGroup(1) : new NioEventLoopGroup(1);
        workGroup = useEpoll ? new EpollEventLoopGroup() : new NioEventLoopGroup();
        // 设置为主从线程模型，Linux 下优先使用原生 Epoll 传输，其余环境回退 NIO
        bootstrap.group(bossGroup, workGroup)
                .channel(useEpoll ? EpollServerSocketChannel.class : NioServerSocketChannel.class)
                // 设置ChannelPipeline，也就是业务职责链，由处理的Handler串联而成，由从线程池处理
                .childHandler(new ChannelInitializer<Channel>() {
                    // 添加处理的Handler，通常包括消息编解码、业务处理，也可以是日志、权限、过滤等
                    @Override
                    protected void initChannel(Channel ch) {
                        // 获取职责链；无状态编解码器与业务处理器默认复用 @Sharable 单例，避免海量连接下的重复分配
                        ChannelPipeline pipeline = ch.pipeline();
                        pipeline.addLast(new IdleStateHandler(60, 0, 0, TimeUnit.SECONDS));
                        pipeline.addLast("http-codec", new HttpServerCodec());
                        pipeline.addLast("aggregator", new HttpObjectAggregator(65535));
                        pipeline.addLast(new WebSocketServerProtocolHandler("/im"));
                        if (shareCodec) {
                            pipeline.addLast("encode", messageProtocolEncoder);
                            pipeline.addLast("decode", messageProtocolDecoder);
                            pipeline.addLast("handler", imChannelHandler);
                        } else {
                            pipeline.addLast("encode", new MessageProtocolEncoder());
                            pipeline.addLast("decode", new MessageProtocolDecoder());
                            pipeline.addLast("handler", new IMChannelHandler());
                        }
                    }
                })
                // bootstrap 还可以设置TCP参数，根据需要可以分别设置主线程池和从线程池参数，来优化服务端性能。
                // 其中主线程池使用option方法来设置，从线程池使用childOption方法设置。
                // backlog表示主线程池中在套接口排队的最大数量，队列由未连接队列（三次握手未完成的）和已连接队列
                // 过小会在重连风暴时丢弃 SYN，客户端要等 1s 以上的重传；实际上限取 min(该值, net.core.somaxconn)
                .option(ChannelOption.SO_BACKLOG, 1024)
                // 表示连接保活，相当于心跳机制，默认为7200s
                .childOption(ChannelOption.SO_KEEPALIVE, true)
                // P3-08 显式配置 Netty 写缓冲区高低水位，配合 channelWritabilityChanged 及时感知慢连接
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, resolveWriteBufferWaterMark());

        try {
            // 绑定端口，启动select线程，轮询监听channel事件，监听到事件之后就会交给从线程池处理
            serverChannels.add(bootstrap.bind(port).sync().channel());
            for (String p : StrUtil.splitTrim(extraPorts, ',')) {
                serverChannels.add(bootstrap.bind(Integer.parseInt(p)).sync().channel());
            }
            // 就绪标志
            this.ready = true;
            log.info("websocket server 初始化完成,transport:{},端口：{} {}", useEpoll ? "epoll" : "nio", port, extraPorts);
            // 等待服务端口关闭
            //channel.closeFuture().sync();
        } catch (InterruptedException e) {
            log.info("websocket server 初始化异常", e);
        }
    }

    @Override
    public void stopAccept() {
        for (Channel channel : serverChannels) {
            if (channel.isOpen()) {
                channel.close().awaitUninterruptibly(3, TimeUnit.SECONDS);
                log.info("websocket server 停止监听,地址：{}", channel.localAddress());
            }
        }
        this.ready = false;
    }

    @Override
    public void stop() {
        if (bossGroup != null && !bossGroup.isShuttingDown() && !bossGroup.isShutdown()) {
            bossGroup.shutdownGracefully();
        }
        if (workGroup != null && !workGroup.isShuttingDown() && !workGroup.isShutdown()) {
            workGroup.shutdownGracefully();
        }
        this.ready = false;
        log.info("websocket server 停止");
    }

    private WriteBufferWaterMark resolveWriteBufferWaterMark() {
        int low = pushProperties != null ? Math.max(8 * 1024, pushProperties.getWriteBufferLowWaterMark()) : 32 * 1024;
        int high = pushProperties != null ? Math.max(low * 2, pushProperties.getWriteBufferHighWaterMark()) : 128 * 1024;
        return new WriteBufferWaterMark(low, high);
    }


}
