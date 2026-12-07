package com.bx.imserver.netty;

import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.mq.MQTopology;
import com.bx.imcommon.mq.RedisMQTemplate;
import jakarta.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@AllArgsConstructor
public class IMServerGroup implements CommandLineRunner {

    public static volatile Long serverId = 0L;

    private final RedisMQTemplate redisMQTemplate;

    private final MQTopology topology;

    private final List<IMServer> imServers;

    /***
     * 判断服务器是否就绪
     *
     **/
    public boolean isReady() {
        for (IMServer imServer : imServers) {
            if (!imServer.isReady()) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void run(String... args) {
        // 初始化SERVER_ID
        String key = IMRedisKey.IM_MAX_SERVER_ID;
        serverId = redisMQTemplate.opsForValue().increment(key, 1);
        // 存活标记先于 topic 创建，清理任务因此不会删除正在启动节点的 topic
        keepAlive();
        // 用户只有连上本节点后才会被路由到这些 topic，所以必须在启动 ws 服务前创建
        topology.ensureNodeTopics(serverId);
        // 启动服务
        for (IMServer imServer : imServers) {
            imServer.start();
        }
    }

    @Scheduled(fixedRate = IMRedisKey.IM_SERVER_ALIVE_RENEW_SECOND, timeUnit = TimeUnit.SECONDS)
    public void keepAlive() {
        if (serverId > 0) {
            redisMQTemplate.opsForValue().set(IMRedisKey.serverAliveKey(serverId), System.currentTimeMillis(),
                    IMRedisKey.IM_SERVER_ALIVE_TTL_SECOND, TimeUnit.SECONDS);
        }
    }

    @PreDestroy
    public void destroy() {
        // 停止服务
        for (IMServer imServer : imServers) {
            imServer.stop();
        }
        if (serverId > 0) {
            redisMQTemplate.delete(IMRedisKey.serverAliveKey(serverId));
        }
    }
}
