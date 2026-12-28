package com.bx.imserver.netty.processor;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson.JSON;
import com.bx.imcommon.contant.IMConstant;
import com.bx.imcommon.contant.IMRedisKey;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMEventType;
import com.bx.imcommon.enums.IMForceLogoutType;
import com.bx.imcommon.model.*;
import com.bx.imcommon.mq.RedisMQTemplate;
import com.bx.imcommon.mq.MQPublisher;
import com.bx.imcommon.util.JwtUtil;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.ConnectionRoutingScript;
import com.bx.imserver.netty.IMServerGroup;
import com.bx.imserver.netty.UserChannelCtxMap;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Objects;

@Slf4j
@Component
@RequiredArgsConstructor
public class LoginProcessor extends AbstractMessageProcessor<IMLoginInfo> {

    private final RedisMQTemplate redisMQTemplate;
    private final MQPublisher mqPublisher;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    @Value("${jwt.accessToken.secret}")
    private String accessTokenSecret;

    void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    void setAccessTokenSecret(String accessTokenSecret) {
        this.accessTokenSecret = accessTokenSecret;
    }

    @Override
    public void process(ChannelHandlerContext ctx, IMLoginInfo loginInfo) {
        if (!JwtUtil.checkSign(loginInfo.getAccessToken(), accessTokenSecret)) {
            ctx.channel().close();
            log.warn("用户token校验不通过，强制下线,token:{}", loginInfo.getAccessToken());
            return;
        }
        String strInfo = JwtUtil.getInfo(loginInfo.getAccessToken());
        IMSessionInfo sessionInfo = JSON.parseObject(strInfo, IMSessionInfo.class);
        Long userId = sessionInfo.getUserId();
        Integer terminal = sessionInfo.getTerminal();
        // 封禁/注销等拒绝建立长连接
        if (Boolean.TRUE.equals(redisMQTemplate.hasKey(StrUtil.join(":", IMRedisKey.IM_USER_DENIED, userId)))) {
            ctx.channel().close();
            log.warn("用户不可用，拒绝连接,userId:{}", userId);
            return;
        }
        log.info("用户登录，userId:{}", userId);
        // P4-FIX3-02(P1-02 & P1-03)：单次 Lua 原子完成代次递增、路由与活跃代次登记及相同 TTL 设置，
        // 并返回先前路由供踢线判断；禁止分配异常回退本地时间戳，失败直接关闭连接并保持不发 ONLINE 事件。
        ConnectionRoutingScript.LoginRegisterResult regResult;
        try {
            regResult = ConnectionRoutingScript.atomicLoginRegister(
                    stringRedisTemplate,
                    redisMQTemplate,
                    userId,
                    terminal,
                    IMServerGroup.serverId,
                    ctx.channel().id().asShortText(),
                    IMConstant.ONLINE_TIMEOUT_SECOND
            );
        } catch (Exception e) {
            log.error("原子登记连接路由与代次失败，关闭连接, userId:{}, terminal:{}", userId, terminal, e);
            clearChannelAttrs(ctx);
            ctx.channel().close();
            return;
        }
        if (regResult == null || StrUtil.isBlank(regResult.connGen())) {
            log.error("原子登记连接路由与代次返回空结果，关闭连接, userId:{}, terminal:{}", userId, terminal);
            clearChannelAttrs(ctx);
            ctx.channel().close();
            return;
        }
        String connGen = regResult.connGen();
        long connSeq = ConnectionRoutingScript.parseV3Seq(connGen);

        // 先写入 Channel 属性，再按单调序号条件安装至本地映射，防止同网关并发登录时旧序号覆盖新连接
        AttributeKey<Long> userIdAttr = AttributeKey.valueOf(ChannelAttrKey.USER_ID);
        AttributeKey<Integer> terminalAttr = AttributeKey.valueOf(ChannelAttrKey.TERMINAL_TYPE);
        AttributeKey<String> devIdAttr = AttributeKey.valueOf(ChannelAttrKey.DEVICE_ID);
        AttributeKey<String> connGenAttr = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);
        AttributeKey<Long> heartBeatAttr = AttributeKey.valueOf(ChannelAttrKey.HEARTBEAT_TIMES);
        ctx.channel().attr(userIdAttr).set(userId);
        ctx.channel().attr(terminalAttr).set(terminal);
        ctx.channel().attr(devIdAttr).set(loginInfo.getDevId());
        ctx.channel().attr(connGenAttr).set(connGen);
        ctx.channel().attr(heartBeatAttr).set(0L);

        UserChannelCtxMap.PutResult putResult =
                UserChannelCtxMap.putChannelCtxIfNewer(userId, terminal, ctx, connSeq);
        if (!putResult.installed()) {
            log.info("并发登录已被更新连接取代，关闭较旧连接, userId:{}, terminal:{}, connGen:{}",
                    userId, terminal, connGen);
            clearChannelAttrs(ctx);
            ctx.channel().close();
            return;
        }

        // 依据原子登记返回的先前路由处理互踢
        Long prevServerId = regResult.prevServerId();
        if (prevServerId != null) {
            if (IMServerGroup.serverId.equals(prevServerId)) {
                ChannelHandlerContext prevCtx = putResult.replaced();
                if (prevCtx != null && !ctx.channel().id().equals(prevCtx.channel().id())) {
                    String prevDevId = prevCtx.channel().attr(devIdAttr).get();
                    if (StrUtil.isEmpty(loginInfo.getDevId()) || !loginInfo.getDevId().equals(prevDevId)) {
                        IMForceLogoutData data = new IMForceLogoutData();
                        data.setType(IMForceLogoutType.KICKED.code());
                        IMSendInfo<IMForceLogoutData> sendInfo = new IMSendInfo<>();
                        sendInfo.setCmd(IMCmdType.FORCE_LOGOUT.code());
                        sendInfo.setData(data);
                        prevCtx.channel().writeAndFlush(sendInfo).addListener(ChannelFutureListener.CLOSE);
                        log.info("异地登录，强制下线,userId:{},终端:{}", userId, terminal);
                    }
                }
            } else {
                String prevConnGen = regResult.prevConnGen();
                if (StrUtil.isBlank(prevConnGen)) {
                    log.warn("跨网关互踢缺少旧连接代次 prevConnGen，跳过发送踢线以防误踢新连接, userId:{}, terminal:{}, prevServerId:{}",
                            userId, terminal, prevServerId);
                } else {
                    IMForceLogoutInfo logoutInfo = new IMForceLogoutInfo();
                    logoutInfo.setUserId(userId);
                    logoutInfo.setTerminal(terminal);
                    logoutInfo.setDevId(loginInfo.getDevId());
                    logoutInfo.setType(IMForceLogoutType.KICKED.code());
                    logoutInfo.setTargetConnGen(prevConnGen);
                    logoutInfo.setAdminCommand(Boolean.FALSE);
                    String queueKey = StrUtil.join(":", IMRedisKey.IM_USER_FORCE_LOGOUT_QUEUE, prevServerId);
                    mqPublisher.sendAsync(queueKey, logoutInfo);
                }
            }
        }
        // 推送用户上线事件给业务层
        IMUserEvent event = new IMUserEvent();
        event.setEventType(IMEventType.ONLINE.code());
        event.setUserInfo(new IMUserInfo(userId, terminal));
        String eventQueue = IMRedisKey.IM_USER_EVENT_QUEUE;
        // 以用户 ID 为 key，保证同一用户的上下线事件落在同一分区、顺序不乱
        mqPublisher.sendAsync(eventQueue, userId.toString(), event);
        // 响应ws
        IMSendInfo<Object> sendInfo = new IMSendInfo<>();
        sendInfo.setCmd(IMCmdType.LOGIN.code());
        ctx.channel().writeAndFlush(sendInfo);
    }

    private static void clearChannelAttrs(ChannelHandlerContext ctx) {
        ctx.channel().attr(AttributeKey.<Long>valueOf(ChannelAttrKey.USER_ID)).set(null);
        ctx.channel().attr(AttributeKey.<Integer>valueOf(ChannelAttrKey.TERMINAL_TYPE)).set(null);
        ctx.channel().attr(AttributeKey.<String>valueOf(ChannelAttrKey.DEVICE_ID)).set(null);
        ctx.channel().attr(AttributeKey.<String>valueOf(ChannelAttrKey.CONN_GEN)).set(null);
        ctx.channel().attr(AttributeKey.<Long>valueOf(ChannelAttrKey.HEARTBEAT_TIMES)).set(null);
    }

    @Override
    public IMLoginInfo transForm(Object o) {
        HashMap map = (HashMap) o;
        return BeanUtil.fillBeanWithMap(map, new IMLoginInfo(), false);
    }
}
