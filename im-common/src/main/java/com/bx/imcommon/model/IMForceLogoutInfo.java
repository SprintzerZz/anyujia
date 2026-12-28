package com.bx.imcommon.model;

import lombok.Data;

/**
 * @author Blue
 * @version 1.0
 */
@Data
public class IMForceLogoutInfo {

    /**
     * 用户id
     */
    private Long userId;

    /**
     * 用户终端类型 IMTerminalType
     */
    private Integer terminal;

    /**
     * 设备id
     */
    private String devId;

    /**
     * 下线类型，见 {@link com.bx.imcommon.enums.IMForceLogoutType}
     */
    private Integer type;

    /**
     * 原因说明（封禁时由管理端传入）
     */
    private String reason;

    /**
     * P4-FIX4-01(P1-01)：目标被踢连接代次（跨网关登录互踢时由原子登记脚本返回的 prevConnGen 填入；管理员强制下线留空）
     */
    private String targetConnGen;

    /**
     * P4-FIX4-01(P1-01)：是否管理员主动强制下线命令（显式区分登录互踢与管理员封禁/注销下线；兼容旧版不传时按 type 判定）
     */
    private Boolean adminCommand;

}
