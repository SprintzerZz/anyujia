package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 出租方式
 */
@AllArgsConstructor
public enum RentType {

    WHOLE(1, "整租"),
    SHARED(2, "合租");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public static boolean isValid(Integer code) {
        for (RentType type : values()) {
            if (type.code.equals(code)) {
                return true;
            }
        }
        return false;
    }

    public String desc() {
        return this.desc;
    }
}
