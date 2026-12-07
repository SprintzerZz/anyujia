package com.bx.implatform.enums;

import lombok.AllArgsConstructor;

/**
 * 电子合同状态
 */
@AllArgsConstructor
public enum ContractStatus {

    PENDING(0, "待租客签署"),
    SIGNED(1, "已签署"),
    REJECTED(2, "租客已拒绝"),
    CANCELED(3, "房东已撤销");

    private final Integer code;

    private final String desc;

    public Integer code() {
        return this.code;
    }

    public String desc() {
        return this.desc;
    }

    public static ContractStatus fromCode(Integer code) {
        for (ContractStatus item : values()) {
            if (item.code.equals(code)) {
                return item;
            }
        }
        return null;
    }
}
