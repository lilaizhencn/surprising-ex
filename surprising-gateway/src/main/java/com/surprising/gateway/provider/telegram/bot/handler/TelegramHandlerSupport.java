package com.surprising.gateway.provider.telegram.bot.handler;

import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.*;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.*;
import com.surprising.gateway.provider.telegram.bot.service.*;
import com.surprising.product.api.ProductLine;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Telegram Bot Handler 公共辅助：消息渲染、键盘构建、输入校验、会话步进与安全确认。 */
final class TelegramHandlerSupport {
    static final String DIV = "━━━━━━━━━━━━━━━━━━━━";
    static final String DIV_LONG = "━━━━━━━━━━━━━━━━━━━━━━━━━━━━";
    static final List<ProductLine> ALL_LINES =
            List.of(ProductLine.SPOT, ProductLine.LINEAR_PERPETUAL, ProductLine.INVERSE_PERPETUAL);
    static final List<ProductLine> PERP_LINES =
            List.of(ProductLine.LINEAR_PERPETUAL, ProductLine.INVERSE_PERPETUAL);

    private TelegramHandlerSupport() {}

    static void render(
            TelegramBotClient bot,
            long chatId,
            Long msgId,
            String text,
            TelegramInlineKeyboardMarkup kb) {
        if (msgId != null && msgId > 0) bot.editMessageText(chatId, msgId, text, kb);
        else bot.sendMessage(chatId, text, kb);
    }

    static TelegramInlineKeyboardButton cb(String label, String data) {
        return TelegramInlineKeyboardButton.callback(label, data);
    }

    static TelegramInlineKeyboardButton url(String label, String href) {
        return TelegramInlineKeyboardButton.url(label, href);
    }

    static TelegramInlineKeyboardButton webApp(String label, String href) {
        return TelegramInlineKeyboardButton.webApp(label, href);
    }

    static TelegramInlineKeyboardButton backMain() {
        return cb("⬅️ 返回主菜单", "menu:main");
    }

    static List<TelegramInlineKeyboardButton> row(TelegramInlineKeyboardButton... buttons) {
        return List.of(buttons);
    }

    @SafeVarargs
    static TelegramInlineKeyboardMarkup kb(List<TelegramInlineKeyboardButton>... rows) {
        return new TelegramInlineKeyboardMarkup(List.of(rows));
    }

    static TelegramInlineKeyboardMarkup singleRowKb(TelegramInlineKeyboardButton... buttons) {
        return new TelegramInlineKeyboardMarkup(List.of(List.of(buttons)));
    }

    static Locale locale(TelegramI18nService i18n, TelegramUser user) {
        return i18n != null ? i18n.resolveLocale(user) : Locale.ENGLISH;
    }

    static String t(
            TelegramI18nService i18n, String key, Locale loc, String fallback, Object... args) {
        return i18n != null ? i18n.t(key, loc, args) : fallback;
    }

    static String nowTime() {
        return LocalTime.now().toString().substring(0, 8);
    }

    static String errMsg(String msg, String fallback) {
        return msg != null ? msg : fallback;
    }

    static void startStep(
            TelegramSessionService sessions,
            long tgUserId,
            TelegramSessionState.Step step,
            Map<String, Object> data,
            int ttlMinutes) {
        sessions.setState(
                tgUserId,
                step,
                new TelegramSessionState(
                        step, data, Instant.now().plus(Duration.ofMinutes(ttlMinutes))));
    }

    static BigDecimal parsePositive(
            TelegramBotClient bot,
            long chatId,
            String raw,
            String nonPositiveMsg,
            String invalidMsg) {
        try {
            BigDecimal val = new BigDecimal(raw.trim());
            if (val.compareTo(BigDecimal.ZERO) > 0) return val;
            bot.sendMessage(chatId, nonPositiveMsg, null);
        } catch (Exception ex) {
            bot.sendMessage(chatId, invalidMsg, null);
        }
        return null;
    }

    static void sendSecurityConfirm(
            TelegramBotClient bot,
            TelegramSessionService sessions,
            long chatId,
            long tgUserId,
            TelegramSecurityMode mode,
            TelegramSessionState state,
            StringBuilder sb,
            String confirmLabel,
            String confirmCb,
            String cancelLabel,
            String cancelShortLabel,
            String cancelCb,
            TelegramSessionState.Step credStep,
            String actionDesc) {
        var markup = TelegramInlineKeyboardMarkup.builder();
        if (mode == TelegramSecurityMode.CONFIRM_ONLY) {
            sb.append("🛡 <b>安全确认:</b> 快速确认模式\n请核对上述信息无误后，点击确认").append(actionDesc).append("：");
            markup.addRow(cb(confirmLabel, confirmCb), cb(cancelShortLabel, cancelCb));
            sessions.setState(tgUserId, TelegramSessionState.Step.IDLE, state);
        } else {
            boolean isPin = mode == TelegramSecurityMode.TRADE_PASSWORD;
            sb.append(
                            isPin
                                    ? "🔐 <b>安全保护:</b> 交易密码验证\n\n⚠️ 请在下方输入框中回复您的 <b>6 位交易密码</b> 以确认"
                                    : "🛡 <b>安全保护:</b> 2FA / 邮箱验证码\n\n"
                                            + "⚠️ 请在下方输入框中回复您的 <b>6 位动态验证码 (OTP)</b> 以确认")
                    .append(actionDesc)
                    .append("：");
            markup.addRow(cb(cancelLabel, cancelCb));
            sessions.setState(tgUserId, credStep, state);
        }
        bot.sendMessage(chatId, sb.toString(), markup.build());
    }

    static List<ProductLine> enabledLines(
            GatewayProductServices products, List<ProductLine> candidates) {
        var enabled = products.enabled();
        return candidates.stream().filter(enabled::contains).toList();
    }
}
