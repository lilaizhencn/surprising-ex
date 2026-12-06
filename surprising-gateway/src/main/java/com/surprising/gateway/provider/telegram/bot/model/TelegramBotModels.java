package com.surprising.gateway.provider.telegram.bot.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;

public final class TelegramBotModels {
    private TelegramBotModels() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramCallbackQuery(
            @JsonProperty("id") String id,
            @JsonProperty("from") TelegramUser from,
            @JsonProperty("message") TelegramMessage message,
            @JsonProperty("data") String data) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramChat(
            @JsonProperty("id") long id,
            @JsonProperty("type") String type,
            @JsonProperty("title") String title,
            @JsonProperty("username") String username) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramMessage(
            @JsonProperty("message_id") long messageId,
            @JsonProperty("from") TelegramUser from,
            @JsonProperty("chat") TelegramChat chat,
            @JsonProperty("date") Long date,
            @JsonProperty("text") String text) {}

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

    public record TelegramSecuritySettings(
            long userId,
            TelegramSecurityMode securityMode,
            boolean hasTradePin,
            String preferredLanguage,
            Instant updatedAt) {
        public TelegramSecuritySettings(
                long userId,
                TelegramSecurityMode securityMode,
                boolean hasTradePin,
                Instant updatedAt) {
            this(userId, securityMode, hasTradePin, null, updatedAt);
        }

        public static TelegramSecuritySettings defaultFor(long userId) {
            return new TelegramSecuritySettings(
                    userId, TelegramSecurityMode.CONFIRM_ONLY, false, null, Instant.now());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramUpdate(
            @JsonProperty("update_id") long updateId,
            @JsonProperty("message") TelegramMessage message,
            @JsonProperty("callback_query") TelegramCallbackQuery callbackQuery) {
        public Long getFromId() {
            if (message != null && message.from() != null) {
                return message.from().id();
            }
            if (callbackQuery != null && callbackQuery.from() != null) {
                return callbackQuery.from().id();
            }
            return null;
        }

        public Long getChatId() {
            if (message != null && message.chat() != null) {
                return message.chat().id();
            }
            if (callbackQuery != null
                    && callbackQuery.message() != null
                    && callbackQuery.message().chat() != null) {
                return callbackQuery.message().chat().id();
            }
            return null;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramUser(
            @JsonProperty("id") long id,
            @JsonProperty("is_bot") Boolean isBot,
            @JsonProperty("first_name") String firstName,
            @JsonProperty("last_name") String lastName,
            @JsonProperty("username") String username,
            @JsonProperty("language_code") String languageCode) {
        public String getDisplayName() {
            if (firstName != null && lastName != null) {
                return firstName + " " + lastName;
            } else if (firstName != null) {
                return firstName;
            } else if (username != null) {
                return username;
            }
            return "Telegram User " + id;
        }
    }
}
