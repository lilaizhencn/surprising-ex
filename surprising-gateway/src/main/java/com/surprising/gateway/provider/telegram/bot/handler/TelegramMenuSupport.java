package com.surprising.gateway.provider.telegram.bot.handler;

import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramInlineKeyboardButton;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramInlineKeyboardMarkup;

/** Shared rendering helpers for Telegram bot menu handlers. */
final class TelegramMenuSupport {

    private TelegramMenuSupport() {
    }

    static void render(TelegramBotClient botClient, long chatId, Long messageId, String text, TelegramInlineKeyboardMarkup markup) {
        if (messageId != null) {
            botClient.editMessageText(chatId, messageId, text, markup);
        } else {
            botClient.sendMessage(chatId, text, markup);
        }
    }

    static TelegramInlineKeyboardButton backMainButton() {
        return TelegramInlineKeyboardButton.callback("⬅️ 返回主菜单", "menu:main");
    }
}
