package com.surprising.gateway.provider.telegram.bot.model.keyboard;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;

public final class TelegramKeyboardModels {
    private TelegramKeyboardModels() {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelegramInlineKeyboardButton(
            @JsonProperty("text") String text,
            @JsonProperty("callback_data") String callbackData,
            @JsonProperty("url") String url,
            @JsonProperty("web_app") TelegramWebAppInfo webApp) {
        public static TelegramInlineKeyboardButton callback(String text, String callbackData) {
            return new TelegramInlineKeyboardButton(text, callbackData, null, null);
        }

        public static TelegramInlineKeyboardButton url(String text, String url) {
            return new TelegramInlineKeyboardButton(text, null, url, null);
        }

        public static TelegramInlineKeyboardButton webApp(String text, String webAppUrl) {
            return new TelegramInlineKeyboardButton(
                    text, null, null, new TelegramWebAppInfo(webAppUrl));
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelegramInlineKeyboardMarkup(
            @JsonProperty("inline_keyboard")
                    List<List<TelegramInlineKeyboardButton>> inlineKeyboard) {
        public static Builder builder() {
            return new Builder();
        }

        public static class Builder {
            private final List<List<TelegramInlineKeyboardButton>> rows = new ArrayList<>();

            public Builder addRow(TelegramInlineKeyboardButton... buttons) {
                rows.add(List.of(buttons));
                return this;
            }

            public Builder addRow(List<TelegramInlineKeyboardButton> buttons) {
                rows.add(new ArrayList<>(buttons));
                return this;
            }

            public TelegramInlineKeyboardMarkup build() {
                return new TelegramInlineKeyboardMarkup(rows);
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelegramKeyboardButton(
            @JsonProperty("text") String text, @JsonProperty("web_app") TelegramWebAppInfo webApp) {
        public static TelegramKeyboardButton text(String text) {
            return new TelegramKeyboardButton(text, null);
        }

        public static TelegramKeyboardButton webApp(String text, String webAppUrl) {
            return new TelegramKeyboardButton(text, new TelegramWebAppInfo(webAppUrl));
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelegramReplyKeyboardMarkup(
            @JsonProperty("keyboard") List<List<TelegramKeyboardButton>> keyboard,
            @JsonProperty("resize_keyboard") boolean resizeKeyboard,
            @JsonProperty("one_time_keyboard") boolean oneTimeKeyboard,
            @JsonProperty("is_persistent") boolean isPersistent) {
        public static Builder builder() {
            return new Builder();
        }

        public static class Builder {
            private final List<List<TelegramKeyboardButton>> rows = new ArrayList<>();
            private boolean resizeKeyboard = true, oneTimeKeyboard = false, isPersistent = true;

            public Builder addRow(TelegramKeyboardButton... buttons) {
                rows.add(List.of(buttons));
                return this;
            }

            public Builder addRow(List<TelegramKeyboardButton> buttons) {
                rows.add(new ArrayList<>(buttons));
                return this;
            }

            public Builder resizeKeyboard(boolean resize) {
                this.resizeKeyboard = resize;
                return this;
            }

            public Builder oneTimeKeyboard(boolean oneTime) {
                this.oneTimeKeyboard = oneTime;
                return this;
            }

            public Builder isPersistent(boolean persistent) {
                this.isPersistent = persistent;
                return this;
            }

            public TelegramReplyKeyboardMarkup build() {
                return new TelegramReplyKeyboardMarkup(
                        rows, resizeKeyboard, oneTimeKeyboard, isPersistent);
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TelegramWebAppInfo(@JsonProperty("url") String url) {}
}
