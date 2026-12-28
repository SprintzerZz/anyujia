package com.bx.imserver.netty.processor;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.support.spring.FastJsonRedisSerializer;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMEventType;
import com.bx.imcommon.enums.IMForceLogoutType;
import com.bx.imcommon.model.IMForceLogoutData;
import com.bx.imcommon.model.IMForceLogoutInfo;
import com.bx.imcommon.model.IMHeartbeatInfo;
import com.bx.imcommon.model.IMLoginInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imcommon.model.IMSessionInfo;
import com.bx.imcommon.model.IMUserEvent;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imcommon.util.JwtUtil;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.ConnectionRoutingScript;
import com.bx.imserver.netty.IMChannelHandler;
import com.bx.imserver.netty.IMServerGroup;
import com.bx.imserver.netty.UserChannelCtxMap;
import com.bx.imserver.util.SpringContextHolder;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.AttributeKey;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.io.File;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4-FIX3-02(P1-02 & P1-03) 隔离真实 Redis 集成测试：
 * 验证登录原子分配代次+路由+TTL、双网关交错登录、旧心跳/旧断连保护、同网关重连与分配失败关闭连接。
 */
class P4Fix3ConnectionRoutingRealRedisTest {

    private static final String JWT_SECRET = "test-jwt-secret-for-p4fix3-02";

    private static Process redisProcess;
    private static Path tempDir;
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate stringRedisTemplate;
    private static RedisMQTemplate redisMQTemplate;

    @BeforeAll
    static void startIsolatedRedis() throws Exception {
        String redisBin = resolveRedisServerExecutable();
        Assumptions.assumeTrue(redisBin != null, "redis-server not found on PATH; skipping real Redis tests");

        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        tempDir = Files.createTempDirectory("box_im_p4fix3_server_redis_");
        ProcessBuilder pb = new ProcessBuilder(
                redisBin,
                "--bind", "127.0.0.1",
                "--port", Integer.toString(port),
                "--appendonly", "no",
                "--save", "",
                "--loglevel", "warning"
        );
        pb.directory(tempDir.toFile());
        pb.redirectErrorStream(true);
        redisProcess = pb.start();

        Thread.sleep(300L);
        RedisStandaloneConfiguration cfg = new RedisStandaloneConfiguration("127.0.0.1", port);
        connectionFactory = new LettuceConnectionFactory(cfg);
        connectionFactory.afterPropertiesSet();

        stringRedisTemplate = new StringRedisTemplate(connectionFactory);
        stringRedisTemplate.afterPropertiesSet();

        redisMQTemplate = new RedisMQTemplate();
        redisMQTemplate.setConnectionFactory(connectionFactory);
        redisMQTemplate.setValueSerializer(new FastJsonRedisSerializer<>(Object.class));
        redisMQTemplate.setHashValueSerializer(new FastJsonRedisSerializer<>(Object.class));
        redisMQTemplate.setKeySerializer(new StringRedisSerializer());
        redisMQTemplate.setHashKeySerializer(new StringRedisSerializer());
        redisMQTemplate.afterPropertiesSet();

        long deadline = System.currentTimeMillis() + 5000L;
        boolean ready = false;
        while (System.currentTimeMillis() < deadline && redisProcess.isAlive()) {
            try {
                if ("PONG".equals(stringRedisTemplate.getConnectionFactory().getConnection().ping())) {
                    ready = true;
                    break;
                }
            } catch (Exception ignored) {
                Thread.sleep(50);
            }
        }
        Assumptions.assumeTrue(ready, "Isolated redis-server did not become ready in time");
    }

    @AfterAll
    static void stopIsolatedRedis() {
        if (connectionFactory != null) {
            try {
                connectionFactory.destroy();
            } catch (Exception ignored) {
            }
        }
        if (redisProcess != null) {
            redisProcess.destroy();
            try {
                redisProcess.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (redisProcess.isAlive()) {
                redisProcess.destroyForcibly();
            }
        }
        if (tempDir != null) {
            try {
                Files.walk(tempDir)
                        .sorted((a, b) -> b.compareTo(a))
                        .map(Path::toFile)
                        .forEach(File::delete);
            } catch (Exception ignored) {
            }
        }
    }

    @BeforeEach
    void flushDb() {
        stringRedisTemplate.getConnectionFactory().getConnection().serverCommands().flushDb();
        IMServerGroup.serverId = 1L;
        UserChannelCtxMap.removeChannelCtx(1001L, 1);
        UserChannelCtxMap.removeChannelCtx(1002L, 1);
    }

    @AfterEach
    void cleanup() {
        UserChannelCtxMap.removeChannelCtx(1001L, 1);
        UserChannelCtxMap.removeChannelCtx(1002L, 1);
        new SpringContextHolder().setApplicationContext(null);
    }

    @Test
    void twoGatewaysInterleavedLogin_oldHeartbeatAndOldDisconnectDoNotTouchNewConnection() {
        MQPublisher mqPublisher = mock(MQPublisher.class);
        LoginProcessor loginProcessor = new LoginProcessor(redisMQTemplate, mqPublisher);
        loginProcessor.setStringRedisTemplate(stringRedisTemplate);
        loginProcessor.setAccessTokenSecret(JWT_SECRET);

        HeartbeatProcessor heartbeatProcessor = new HeartbeatProcessor(redisMQTemplate);
        heartbeatProcessor.setStringRedisTemplate(stringRedisTemplate);

        ApplicationContext appCtx = mock(ApplicationContext.class);
        when(appCtx.getBean(RedisMQTemplate.class)).thenReturn(redisMQTemplate);
        when(appCtx.getBean(StringRedisTemplate.class)).thenReturn(stringRedisTemplate);
        when(appCtx.getBean(MQPublisher.class)).thenReturn(mqPublisher);
        new SpringContextHolder().setApplicationContext(appCtx);

        EmbeddedChannel chA = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel chB = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        try {
            String token = buildToken(1001L, 1);
            IMLoginInfo loginA = new IMLoginInfo();
            loginA.setAccessToken(token);
            loginA.setDevId("dev-A");

            // 1. Gateway 1 logs in chA
            IMServerGroup.serverId = 1L;
            loginProcessor.process(chA.pipeline().firstContext(), loginA);
            String genA = chA.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
            assertNotNull(genA);
            assertTrue(genA.startsWith("v3_1_1_"), "Expected v3_1_1_*, got: " + genA);
            // Verify FastJson RedisMQTemplate numeric decode compatibility!
            Object serverVal1 = redisMQTemplate.opsForValue().get(IMRedisKey.userServerIdKey(1001L, 1));
            assertEquals("1", String.valueOf(serverVal1));
            assertEquals(genA, stringRedisTemplate.opsForValue().get(IMRedisKey.userConnGenKey(1001L, 1)));
            Long ttlRoute1 = stringRedisTemplate.getExpire(IMRedisKey.userServerIdKey(1001L, 1), TimeUnit.SECONDS);
            Long ttlGen1 = stringRedisTemplate.getExpire(IMRedisKey.userConnGenKey(1001L, 1), TimeUnit.SECONDS);
            assertTrue(ttlRoute1 != null && ttlGen1 != null && Math.abs(ttlRoute1 - ttlGen1) <= 1,
                    "Route and connGen TTL must match: route=" + ttlRoute1 + ", gen=" + ttlGen1);

            // 2. Gateway 2 logs in chB (simulating another gateway instance)
            IMLoginInfo loginB = new IMLoginInfo();
            loginB.setAccessToken(token);
            loginB.setDevId("dev-B");
            IMServerGroup.serverId = 2L;
            loginProcessor.process(chB.pipeline().firstContext(), loginB);
            String genB = chB.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
            assertNotNull(genB);
            assertTrue(genB.startsWith("v3_2_2_"), "Expected v3_2_2_*, got: " + genB);
            assertEquals("2", String.valueOf(redisMQTemplate.opsForValue().get(IMRedisKey.userServerIdKey(1001L, 1))));
            assertEquals(genB, stringRedisTemplate.opsForValue().get(IMRedisKey.userConnGenKey(1001L, 1)));

            // Kick command MUST have been sent to previous gateway 1!
            ArgumentCaptor<IMForceLogoutInfo> kickCaptor = ArgumentCaptor.forClass(IMForceLogoutInfo.class);
            verify(mqPublisher, times(1)).sendAsync(
                    eq(IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE + ":1"), kickCaptor.capture());
            assertEquals(1001L, kickCaptor.getValue().getUserId());

            // 3. Lower TTL of Gateway 2's keys to 10s, then send 10th heartbeat from STALE Gateway 1 chA
            stringRedisTemplate.expire(IMRedisKey.userServerIdKey(1001L, 1), 10, TimeUnit.SECONDS);
            stringRedisTemplate.expire(IMRedisKey.userConnGenKey(1001L, 1), 10, TimeUnit.SECONDS);
            chA.attr(AttributeKey.<Long>valueOf(ChannelAttrKey.HEARTBEAT_TIMES)).set(9L);
            IMServerGroup.serverId = 1L;
            heartbeatProcessor.process(chA.pipeline().firstContext(), new IMHeartbeatInfo());
            // Stale heartbeat MUST NOT renew Gateway 2's keys!
            Long ttlAfterStaleHb = stringRedisTemplate.getExpire(IMRedisKey.userServerIdKey(1001L, 1), TimeUnit.SECONDS);
            assertTrue(ttlAfterStaleHb != null && ttlAfterStaleHb <= 10L,
                    "Stale gateway heartbeat must not renew new gateway TTL, got: " + ttlAfterStaleHb);

            // 4. Current Gateway 2 chB 10th heartbeat MUST renew BOTH keys to ONLINE_TIMEOUT_SECOND!
            chB.attr(AttributeKey.<Long>valueOf(ChannelAttrKey.HEARTBEAT_TIMES)).set(9L);
            IMServerGroup.serverId = 2L;
            heartbeatProcessor.process(chB.pipeline().firstContext(), new IMHeartbeatInfo());
            Long ttlRouteRenewed = stringRedisTemplate.getExpire(IMRedisKey.userServerIdKey(1001L, 1), TimeUnit.SECONDS);
            Long ttlGenRenewed = stringRedisTemplate.getExpire(IMRedisKey.userConnGenKey(1001L, 1), TimeUnit.SECONDS);
            assertTrue(ttlRouteRenewed != null && ttlRouteRenewed > 30L && ttlGenRenewed != null && ttlGenRenewed > 30L,
                    "Current connection heartbeat must renew both keys: route=" + ttlRouteRenewed + ", gen=" + ttlGenRenewed);

            // 5. Stale Gateway 1 disconnects chA (even if local map on GW1 still pointed to chA)
            UserChannelCtxMap.addChannelCtx(1001L, 1, chA.pipeline().firstContext());
            IMChannelHandler handler = new IMChannelHandler();
            IMServerGroup.serverId = 1L;
            handler.handlerRemoved(chA.pipeline().firstContext());
            // Redis MUST still hold Gateway 2's route and connGen, and NO OFFLINE event published!
            assertEquals("2", String.valueOf(redisMQTemplate.opsForValue().get(IMRedisKey.userServerIdKey(1001L, 1))));
            assertEquals(genB, stringRedisTemplate.opsForValue().get(IMRedisKey.userConnGenKey(1001L, 1)));
            ArgumentCaptor<IMUserEvent> eventCaptor = ArgumentCaptor.forClass(IMUserEvent.class);
            verify(mqPublisher, times(2)).sendAsync(eq(IMRedisKey.IM_USER_EVENT_QUEUE), eq("1001"), eventCaptor.capture());
            assertTrue(eventCaptor.getAllValues().stream()
                    .noneMatch(e -> IMEventType.OFFLINE.code().equals(e.getEventType())));

            // 6. Active Gateway 2 disconnects chB -> atomically cleans BOTH keys and publishes OFFLINE!
            UserChannelCtxMap.addChannelCtx(1001L, 1, chB.pipeline().firstContext());
            IMServerGroup.serverId = 2L;
            handler.handlerRemoved(chB.pipeline().firstContext());
            assertNull(stringRedisTemplate.opsForValue().get(IMRedisKey.userServerIdKey(1001L, 1)));
            assertNull(stringRedisTemplate.opsForValue().get(IMRedisKey.userConnGenKey(1001L, 1)));
            ArgumentCaptor<IMUserEvent> allEvents = ArgumentCaptor.forClass(IMUserEvent.class);
            verify(mqPublisher, times(3)).sendAsync(eq(IMRedisKey.IM_USER_EVENT_QUEUE), eq("1001"), allEvents.capture());
            assertEquals(IMEventType.OFFLINE.code(), allEvents.getAllValues().get(2).getEventType());
        } finally {
            chA.finishAndReleaseAll();
            chB.finishAndReleaseAll();
        }
    }

    @Test
    void sameGatewayReconnectAndRedisMQTemplateFallbackAndLoginFailureClose() {
        MQPublisher mqPublisher = mock(MQPublisher.class);
        // Deliberately DO NOT set stringRedisTemplate -> verifies RedisMQTemplate + StringRedisSerializer fallback!
        LoginProcessor loginProcessor = new LoginProcessor(redisMQTemplate, mqPublisher);
        loginProcessor.setAccessTokenSecret(JWT_SECRET);

        ApplicationContext appCtx = mock(ApplicationContext.class);
        when(appCtx.getBean(RedisMQTemplate.class)).thenReturn(redisMQTemplate);
        when(appCtx.getBean(MQPublisher.class)).thenReturn(mqPublisher);
        new SpringContextHolder().setApplicationContext(appCtx);

        EmbeddedChannel ch1 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel ch2 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel chFail = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        try {
            String token = buildToken(1002L, 1);
            IMLoginInfo login1 = new IMLoginInfo();
            login1.setAccessToken(token);
            login1.setDevId("dev-1");
            IMLoginInfo login2 = new IMLoginInfo();
            login2.setAccessToken(token);
            login2.setDevId("dev-2");

            IMServerGroup.serverId = 5L;
            ChannelHandlerContext ctx1 = ch1.pipeline().firstContext();
            ChannelHandlerContext ctx2 = ch2.pipeline().firstContext();
            loginProcessor.process(ctx1, login1);
            loginProcessor.process(ctx2, login2);

            // ch2 replaced ch1 in UserChannelCtxMap, and ch1 received LOGIN followed by FORCE_LOGOUT!
            assertSame(ctx2, UserChannelCtxMap.getChannelCtx(1002L, 1));
            Object loginResp = ch1.readOutbound();
            assertTrue(loginResp instanceof IMSendInfo<?> info && IMCmdType.LOGIN.code().equals(info.getCmd()));
            Object kickedMsg = ch1.readOutbound();
            assertNotNull(kickedMsg);
            assertTrue(kickedMsg instanceof IMSendInfo<?> info && IMCmdType.FORCE_LOGOUT.code().equals(info.getCmd()));

            // Old ch1 disconnect MUST NOT remove ch2 from local map, MUST NOT delete Redis, MUST NOT publish OFFLINE
            IMChannelHandler handler = new IMChannelHandler();
            handler.handlerRemoved(ctx1);
            assertSame(ctx2, UserChannelCtxMap.getChannelCtx(1002L, 1));
            assertEquals("5", String.valueOf(redisMQTemplate.opsForValue().get(IMRedisKey.userServerIdKey(1002L, 1))));
            String gen2 = ch2.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
            assertEquals(gen2, stringRedisTemplate.opsForValue().get(IMRedisKey.userConnGenKey(1002L, 1)));

            // Concurrent out-of-order local install: lower v3 seq MUST NOT overwrite higher v3 seq
            ch1.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).set("v3_1_5_old");
            UserChannelCtxMap.PutResult stalePut = UserChannelCtxMap.putChannelCtxIfNewer(
                    1002L, 1, ctx1, ConnectionRoutingScript.parseV3Seq("v3_1_5_old"));
            assertFalse(stalePut.installed());
            assertSame(ctx2, UserChannelCtxMap.getChannelCtx(1002L, 1));

            // P1-02: Redis failure during login allocation MUST NOT fall back to timestamp; MUST close channel & skip ONLINE!
            RedisMQTemplate brokenRedis = mock(RedisMQTemplate.class);
            when(brokenRedis.hasKey(anyString())).thenReturn(false);
            when(brokenRedis.execute(any(), any(), any(), any(), any(Object[].class)))
                    .thenThrow(new RuntimeException("redis unavailable"));
            MQPublisher failPublisher = mock(MQPublisher.class);
            LoginProcessor failLogin = new LoginProcessor(brokenRedis, failPublisher);
            failLogin.setAccessTokenSecret(JWT_SECRET);

            IMLoginInfo loginFail = new IMLoginInfo();
            loginFail.setAccessToken(buildToken(1003L, 1));
            loginFail.setDevId("dev-fail");

            failLogin.process(chFail.pipeline().firstContext(), loginFail);

            assertFalse(chFail.isOpen(), "Failed login registration MUST close channel");
            assertNull(UserChannelCtxMap.getChannelCtx(1003L, 1), "Failed login MUST NOT bind UserChannelCtxMap");
            assertNull(chFail.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get());
            assertNull(chFail.readOutbound(), "Failed login MUST NOT send LOGIN response");
            verify(failPublisher, never()).sendAsync(eq(IMRedisKey.IM_USER_EVENT_QUEUE), anyString(), any());
        } finally {
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
            chFail.finishAndReleaseAll();
        }
    }

    @Test
    void p4fix4_01_p101_crossGatewayDelayedKickMustNotKillNewerConnection() {
        MQPublisher mqPublisher = mock(MQPublisher.class);
        LoginProcessor loginProcessor = new LoginProcessor(redisMQTemplate, mqPublisher);
        loginProcessor.setStringRedisTemplate(stringRedisTemplate);
        loginProcessor.setAccessTokenSecret(JWT_SECRET);

        ForceLogoutProcessor forceLogoutProcessor = new ForceLogoutProcessor();

        EmbeddedChannel chA1 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel chB = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel chA2 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        try {
            String token = buildToken(1001L, 1);

            // 1. User logs in on Gateway A (serverId=1, chA1)
            IMLoginInfo loginA1 = new IMLoginInfo();
            loginA1.setAccessToken(token);
            loginA1.setDevId("dev-A1");
            IMServerGroup.serverId = 1L;
            loginProcessor.process(chA1.pipeline().firstContext(), loginA1);
            String genA1 = chA1.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
            assertNotNull(chA1.readOutbound()); // LOGIN

            // 2. User logs in on Gateway B (serverId=2, chB) -> B emits kick to Gateway A carrying prevConnGen=genA1
            IMLoginInfo loginB = new IMLoginInfo();
            loginB.setAccessToken(token);
            loginB.setDevId("dev-B");
            IMServerGroup.serverId = 2L;
            loginProcessor.process(chB.pipeline().firstContext(), loginB);
            assertNotNull(chB.readOutbound()); // LOGIN

            ArgumentCaptor<IMForceLogoutInfo> kickCaptor = ArgumentCaptor.forClass(IMForceLogoutInfo.class);
            verify(mqPublisher, times(1)).sendAsync(
                    eq(IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE + ":1"), kickCaptor.capture());
            IMForceLogoutInfo delayedKickFromB = kickCaptor.getValue();
            assertEquals(genA1, delayedKickFromB.getTargetConnGen(), "Cross-gateway kick must carry prevConnGen");
            assertEquals(Boolean.FALSE, delayedKickFromB.getAdminCommand());

            // 3. Before B's kick arrives at A, user re-logs in on Gateway A (chA2, v3_3_1_...)
            IMLoginInfo loginA2 = new IMLoginInfo();
            loginA2.setAccessToken(token);
            loginA2.setDevId("dev-A2");
            IMServerGroup.serverId = 1L;
            loginProcessor.process(chA2.pipeline().firstContext(), loginA2);
            assertNotNull(chA2.readOutbound()); // LOGIN
            assertSame(chA2.pipeline().firstContext(), UserChannelCtxMap.getChannelCtx(1001L, 1));

            // 4. Delayed kick from B finally arrives at Gateway A (including duplicate consumption & empty devId)
            forceLogoutProcessor.process(delayedKickFromB);
            delayedKickFromB.setDevId("");
            forceLogoutProcessor.process(delayedKickFromB);

            // chA2 is v3_3, MUST NOT be kicked by delayed kick meant for v3_1!
            assertTrue(chA2.isOpen(), "Delayed kick from Gateway B must NOT close newer connection chA2 on Gateway A");
            assertNull(chA2.readOutbound(), "Newer connection chA2 must NOT receive FORCE_LOGOUT");

            // 5. Legacy kick missing targetConnGen (rolling upgrade: upgraded consumer + old producer) MUST be rejected
            IMForceLogoutInfo legacyKickWithoutGen = new IMForceLogoutInfo();
            legacyKickWithoutGen.setUserId(1001L);
            legacyKickWithoutGen.setTerminal(1);
            legacyKickWithoutGen.setDevId("dev-legacy");
            legacyKickWithoutGen.setType(IMForceLogoutType.KICKED.code());
            forceLogoutProcessor.process(legacyKickWithoutGen);
            assertTrue(chA2.isOpen(), "Legacy kick without targetConnGen must NOT close active connection");
            assertNull(chA2.readOutbound());

            // 6. Normal cross-gateway kick matching exact targetConnGen MUST kick that exact channel, and duplicate consume is idempotent
            String genA2 = chA2.attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).get();
            IMForceLogoutInfo validKick = new IMForceLogoutInfo();
            validKick.setUserId(1001L);
            validKick.setTerminal(1);
            validKick.setDevId("dev-other");
            validKick.setType(IMForceLogoutType.KICKED.code());
            validKick.setTargetConnGen(genA2);
            validKick.setAdminCommand(Boolean.FALSE);
            forceLogoutProcessor.process(validKick);
            assertFalse(chA2.isOpen(), "Valid kick matching targetConnGen MUST close target channel");
            Object kickFrame = chA2.readOutbound();
            assertTrue(kickFrame instanceof IMSendInfo<?> info && IMCmdType.FORCE_LOGOUT.code().equals(info.getCmd()));
            // Duplicate consumption after close does nothing
            forceLogoutProcessor.process(validKick);
            assertNull(chA2.readOutbound());
        } finally {
            chA1.finishAndReleaseAll();
            chB.finishAndReleaseAll();
            chA2.finishAndReleaseAll();
        }
    }

    @Test
    void p4fix4_01_p101_adminForceLogoutRetainsOriginalSemanticsWithAndWithoutAdminFlag() {
        MQPublisher mqPublisher = mock(MQPublisher.class);
        LoginProcessor loginProcessor = new LoginProcessor(redisMQTemplate, mqPublisher);
        loginProcessor.setStringRedisTemplate(stringRedisTemplate);
        loginProcessor.setAccessTokenSecret(JWT_SECRET);
        ForceLogoutProcessor forceLogoutProcessor = new ForceLogoutProcessor();

        EmbeddedChannel ch1 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        EmbeddedChannel ch2 = new EmbeddedChannel(DefaultChannelId.newInstance(), new ChannelInboundHandlerAdapter());
        try {
            IMServerGroup.serverId = 1L;
            IMLoginInfo login1 = new IMLoginInfo();
            login1.setAccessToken(buildToken(1001L, 1));
            login1.setDevId("dev-1");
            loginProcessor.process(ch1.pipeline().firstContext(), login1);
            assertNotNull(ch1.readOutbound());

            // New admin BANNED command (adminCommand=true, targetConnGen=null) MUST close active connection
            IMForceLogoutInfo adminBan = new IMForceLogoutInfo();
            adminBan.setUserId(1001L);
            adminBan.setTerminal(1);
            adminBan.setType(IMForceLogoutType.BANNED.code());
            adminBan.setReason("violation");
            adminBan.setAdminCommand(Boolean.TRUE);
            forceLogoutProcessor.process(adminBan);

            assertFalse(ch1.isOpen(), "Admin BANNED must close active connection");
            Object frame1 = ch1.readOutbound();
            assertTrue(frame1 instanceof IMSendInfo<?> info
                    && IMCmdType.FORCE_LOGOUT.code().equals(info.getCmd())
                    && info.getData() instanceof IMForceLogoutData data
                    && IMForceLogoutType.BANNED.code().equals(data.getType())
                    && "violation".equals(data.getReason()));

            // Legacy admin UNREG command (adminCommand=null, targetConnGen=null) MUST also close active connection
            IMLoginInfo login2 = new IMLoginInfo();
            login2.setAccessToken(buildToken(1002L, 1));
            login2.setDevId("dev-2");
            loginProcessor.process(ch2.pipeline().firstContext(), login2);
            assertNotNull(ch2.readOutbound());

            IMForceLogoutInfo legacyAdminUnreg = new IMForceLogoutInfo();
            legacyAdminUnreg.setUserId(1002L);
            legacyAdminUnreg.setTerminal(1);
            legacyAdminUnreg.setType(IMForceLogoutType.UNREG.code());
            legacyAdminUnreg.setReason("unregistered");
            forceLogoutProcessor.process(legacyAdminUnreg);

            assertFalse(ch2.isOpen(), "Legacy admin UNREG must close active connection");
            Object frame2 = ch2.readOutbound();
            assertTrue(frame2 instanceof IMSendInfo<?> info
                    && IMCmdType.FORCE_LOGOUT.code().equals(info.getCmd())
                    && info.getData() instanceof IMForceLogoutData data
                    && IMForceLogoutType.UNREG.code().equals(data.getType()));
        } finally {
            ch1.finishAndReleaseAll();
            ch2.finishAndReleaseAll();
        }
    }

    private static String buildToken(Long userId, Integer terminal) {
        IMSessionInfo session = new IMSessionInfo();
        session.setUserId(userId);
        session.setTerminal(terminal);
        return JwtUtil.sign(userId, JSON.toJSONString(session), 3600L, JWT_SECRET);
    }

    private static String resolveRedisServerExecutable() {
        String[] candidates = {"redis-server", "redis-server.exe"};
        for (String candidate : candidates) {
            try {
                Process p = new ProcessBuilder(candidate, "--version").start();
                if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0) {
                    return candidate;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }
}
