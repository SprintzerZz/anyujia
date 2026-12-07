package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 站内通知类型
 */
@AllArgsConstructor
public enum NotificationType {

    LANDLORD_APPLY(1, "房东认证"),
    HOUSE_REVIEW(2, "房源审核"),
    APPOINTMENT(3, "预约看房"),
    REPORT_RESULT(4, "举报结果"),
    HOUSE_OFFLINE(5, "房源被下架"),
    CONTRACT(6, "电子合同"),
    REVIEW(7, "租后评价");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }

}
