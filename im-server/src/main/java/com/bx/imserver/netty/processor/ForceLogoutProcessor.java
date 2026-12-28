package com.bx.imserver.netty.processor;

import cn.hutool.core.util.StrUtil;
import com.bx.imcommon.enums.IMCmdType;
import com.bx.imcommon.enums.IMForceLogoutType;
import com.bx.imcommon.model.IMForceLogoutData;
import com.bx.imcommon.model.IMForceLogoutInfo;
import com.bx.imcommon.model.IMSendInfo;
import com.bx.imserver.constant.ChannelAttrKey;
import com.bx.imserver.netty.UserChannelCtxMap;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * @author Blue
 * @version 1.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ForceLogoutProcessor extends AbstractMessageProcessor<IMForceLogoutInfo> {

    private static final AttributeKey<String> DEV_ID_ATTR = AttributeKey.valueOf(ChannelAttrKey.DEVICE_ID);
    private static final AttributeKey<String> CONN_GEN_ATTR = AttributeKey.valueOf(ChannelAttrKey.CONN_GEN);
    private static final AttributeKey<Boolean> KICK_SENT_ATTR = AttributeKey.valueOf("FORCE_LOGOUT_KICK_SENT");

    @Override
    public void process(IMForceLogoutInfo info) {
        if (info == null || info.getUserId() == null || info.getTerminal() == null) {
            return;
        }
        boolean adminCommand = isAdminCommand(info);
        if (!adminCommand) {
            if (StrUtil.isBlank(info.getTargetConnGen())) {
                log.warn("跨网关登录互踢缺少目标连接代次 targetConnGen，拒绝关闭当前连接以防误踢, userId:{}, terminal:{}, devId:{}",
                        info.getUserId(), info.getTerminal(), info.getDevId());
                return;
            }
        }
        ChannelHandlerContext context = UserChannelCtxMap.getChannelCtx(info.getUserId(), info.getTerminal());
        if (Objects.isNull(context) || !context.channel().isOpen()) {
            return;
        }
        if (!adminCommand) {
            String currentConnGen = context.channel().attr(CONN_GEN_ATTR).get();
            if (!Objects.equals(info.getTargetConnGen(), currentConnGen)) {
                log.info("跨网关登录互踢目标代次不匹配，忽略过期或重复踢线, userId:{}, terminal:{}, targetConnGen:{}, currentConnGen:{}",
                        info.getUserId(), info.getTerminal(), info.getTargetConnGen(), currentConnGen);
                return;
            }
            String devId = context.channel().attr(DEV_ID_ATTR).get();
            if (!StrUtil.isEmpty(info.getDevId()) && info.getDevId().equals(devId)) {
                return;
            }
            // 针对同一 Channel 实例防重复消费重复写帧
            if (context.channel().attr(KICK_SENT_ATTR).setIfAbsent(Boolean.TRUE) != null) {
                log.debug("同一连接实例已下发过互踢指令，忽略重复消费, userId:{}, terminal:{}, targetConnGen:{}",
                        info.getUserId(), info.getTerminal(), info.getTargetConnGen());
                return;
            }
            // 再次确认该 Channel 实例代次未变且仍打开后直接关闭该实例
            if (!Objects.equals(info.getTargetConnGen(), context.channel().attr(CONN_GEN_ATTR).get())
                    || !context.channel().isOpen()) {
                return;
            }
            sendAndClose(context, info);
            log.info("异地登录跨网关强制下线,userId:{},终端:{},targetConnGen:{}",
                    info.getUserId(), info.getTerminal(), info.getTargetConnGen());
            return;
        }
        // 管理员主动强制下线（封禁/注销等）保留原语义，直接下线当前活跃连接
        String devId = context.channel().attr(DEV_ID_ATTR).get();
        if (StrUtil.isEmpty(info.getDevId()) || !info.getDevId().equals(devId)) {
            sendAndClose(context, info);
            log.info("管理员强制下线,userId:{},终端:{},type:{}", info.getUserId(), info.getTerminal(), info.getType());
        }
    }

    private static boolean isAdminCommand(IMForceLogoutInfo info) {
        if (Boolean.TRUE.equals(info.getAdminCommand())) {
            return true;
        }
        if (Boolean.FALSE.equals(info.getAdminCommand())) {
            return false;
        }
        // 兼容滚动升级中旧版管理端/旧版网关不传 adminCommand 字段：
        // type == KICKED 或 type 缺失一律视为登录互踢，强制校验 targetConnGen；BANNED/UNREG 等非 KICKED 类型保留管理员下线语义。
        return info.getType() != null && !IMForceLogoutType.KICKED.code().equals(info.getType());
    }

    private static void sendAndClose(ChannelHandlerContext context, IMForceLogoutInfo info) {
        IMForceLogoutData data = new IMForceLogoutData();
        data.setType(info.getType());
        data.setReason(info.getReason());
        IMSendInfo<IMForceLogoutData> sendInfo = new IMSendInfo<>();
        sendInfo.setCmd(IMCmdType.FORCE_LOGOUT.code());
        sendInfo.setData(data);
        context.channel().writeAndFlush(sendInfo).addListener(ChannelFutureListener.CLOSE);
    }
}
