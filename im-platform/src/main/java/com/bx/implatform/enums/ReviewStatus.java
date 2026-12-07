package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 审核状态
 */
@AllArgsConstructor
public enum ReviewStatus {

    PENDING(0, "待审核"),
    APPROVED(1, "已通过"),
    REJECTED(2, "已驳回");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }
}
