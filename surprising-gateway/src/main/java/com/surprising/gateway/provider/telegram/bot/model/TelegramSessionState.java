package com.surprising.gateway.provider.telegram.bot.model;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public class TelegramSessionState {
    public enum Step {
        IDLE,
        WITHDRAW_AWAITING_ADDRESS,
        WITHDRAW_AWAITING_AMOUNT,
        WITHDRAW_AWAITING_CREDENTIAL,
        TRADE_AWAITING_QUANTITY,
        TRADE_AWAITING_PRICE,
        TRADE_AWAITING_CREDENTIAL,
        TRANSFER_AWAITING_AMOUNT,
        SETTINGS_AWAITING_NEW_PIN,
        KOL_AWAITING_CUSTOM_SHARE
    }

    private final Step step;
    private final Map<String, Object> data;
    private final Instant expireAt;

    public TelegramSessionState(Step step, Map<String, Object> data, Instant expireAt) {
        this.step = step;
        this.data = data != null ? new HashMap<>(data) : new HashMap<>();
        this.expireAt = expireAt;
    }

    public Step getStep() {
        return step;
    }

    public Map<String, Object> getData() {
        return data;
    }

    public Instant getExpireAt() {
        return expireAt;
    }

    public boolean isExpired(Instant now) {
        return now.isAfter(expireAt);
    }

    public TelegramSessionState withStep(Step newStep, Instant newExpireAt) {
        return new TelegramSessionState(newStep, this.data, newExpireAt);
    }

    public TelegramSessionState putData(String key, Object value) {
        this.data.put(key, value);
        return this;
    }
}
