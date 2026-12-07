package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 举报原因
 */
@AllArgsConstructor
public enum ReportReason {

    FAKE(1, "虚假房源"),
    PRICE(2, "价格不实"),
    RENTED(3, "已出租"),
    AGENT(4, "中介冒充房东"),
    OTHER(5, "其他");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }

    public static ReportReason fromCode(Integer code) {
        for (ReportReason item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        return null;
    }

}
