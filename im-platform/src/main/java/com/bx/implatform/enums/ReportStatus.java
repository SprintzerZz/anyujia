package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 举报处理状态
 */
@AllArgsConstructor
public enum ReportStatus {

    PENDING(0, "待处理"),
    OFFLINE(1, "已下架房源"),
    DISMISSED(2, "举报不成立");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }

}
