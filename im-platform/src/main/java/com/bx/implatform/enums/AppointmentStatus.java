package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 预约看房状态
 */
@AllArgsConstructor
public enum AppointmentStatus {

    PENDING(0, "待确认"),
    CONFIRMED(1, "已确认"),
    REJECTED(2, "已拒绝"),
    CANCELED(3, "已取消");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }

    public static AppointmentStatus fromCode(Integer code) {
        for (AppointmentStatus item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        return null;
    }

}
