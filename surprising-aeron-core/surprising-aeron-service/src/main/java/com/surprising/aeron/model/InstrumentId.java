package com.surprising.aeron.model;

import com.surprising.product.api.utils.InstrumentIds;

/** 永久币对编号文本的规范形式校验。编号必须是十进制正整数原文，不允许空值、前导零、非数字字符或超出 int 范围。 */
public final class InstrumentId {
    private InstrumentId() {}

    public static String requireValid(String value) {
        InstrumentIds.parse(value);
        return value;
    }
}
