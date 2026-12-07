package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 房源状态
 */
@AllArgsConstructor
public enum HouseStatus {

    PENDING(0, "待审核"),
    ONLINE(1, "已上架"),
    REJECTED(2, "已驳回"),
    OFFLINE(3, "已下架");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }
}
