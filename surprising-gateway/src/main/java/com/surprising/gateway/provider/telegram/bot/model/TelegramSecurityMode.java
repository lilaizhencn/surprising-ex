package com.surprising.gateway.provider.telegram.bot.model;

import com.surprising.trading.api.utils.Guards;
public enum TelegramSecurityMode {
    CONFIRM_ONLY,
    TRADE_PASSWORD,
    OTP_VERIFY;

    public static TelegramSecurityMode fromString(String value) {
        if (Guards.isBlank(value)) {
            return CONFIRM_ONLY;
        }
        try {
            return TelegramSecurityMode.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return CONFIRM_ONLY;
        }
    }
}
