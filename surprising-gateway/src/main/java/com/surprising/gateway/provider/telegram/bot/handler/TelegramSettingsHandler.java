package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.gateway.provider.telegram.bot.service.*;
import java.util.Locale;
import org.springframework.stereotype.Component;

@Component
public class TelegramSettingsHandler {
    private final TelegramAuthHandler authHandler;
    private final TelegramBotSecurityService securityService;
    private final TelegramSessionService sessionService;
    private final TelegramBotClient botClient;
    private final TelegramI18nService i18n;

    public TelegramSettingsHandler(
            TelegramAuthHandler authHandler,
            TelegramBotSecurityService securityService,
            TelegramSessionService sessionService,
            TelegramBotClient botClient,
            TelegramI18nService i18n) {
        this.authHandler = authHandler;
        this.securityService = securityService;
        this.sessionService = sessionService;
        this.botClient = botClient;
        this.i18n = i18n;
    }

    public void renderSettings(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        TelegramSecuritySettings settings = securityService.getSettings(userId);
        Locale loc = i18n.resolveLocale(tgUser);
        String modeKey = "settings.mode." + settings.securityMode().name().toLowerCase(Locale.ROOT);
        String pinDesc =
                i18n.t(settings.hasTradePin() ? "settings.pin_set" : "settings.pin_unset", loc);
        String text =
                i18n.t("settings.title", loc)
                        + "\n"
                        + DIV
                        + "\n"
                        + i18n.t("settings.uid", loc, userId)
                        + "\n"
                        + i18n.t("settings.mode_label", loc)
                        + "\n"
                        + i18n.t(modeKey, loc)
                        + "\n"
                        + i18n.t("settings.pin_status", loc)
                        + " "
                        + pinDesc
                        + "\n"
                        + "🌐 <b>"
                        + i18n.t(
                                "settings.lang.current",
                                loc,
                                TelegramI18nService.getLanguageDisplayName(loc))
                        + "</b>\n\n"
                        + i18n.t("settings.intro_hint", loc);
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb(
                                        i18n.t("settings.btn.set_confirm_only", loc),
                                        "settings:mode:CONFIRM_ONLY"),
                                cb(
                                        i18n.t("settings.btn.set_trade_password", loc),
                                        "settings:mode:TRADE_PASSWORD")),
                        row(
                                cb(
                                        i18n.t("settings.btn.set_otp_verify", loc),
                                        "settings:mode:OTP_VERIFY")),
                        row(
                                cb(i18n.t("settings.btn.setup_pin", loc), "settings:begin_pin"),
                                cb(i18n.t("settings.btn.lang_menu", loc), "settings:lang:menu")),
                        row(cb(i18n.t("menu.btn.back", loc), "menu:main"))));
    }

    public void renderLanguageSettings(long chatId, Long messageId, TelegramUser tgUser) {
        Locale current = i18n.resolveLocale(tgUser);
        String text =
                i18n.t("settings.lang.title", current)
                        + "\n"
                        + DIV
                        + "\n"
                        + i18n.t("settings.lang.choose_prompt", current);
        var markup = TelegramInlineKeyboardMarkup.builder();
        for (var lang : i18n.getSupportedLanguages()) {
            boolean selected = lang.locale().getLanguage().equalsIgnoreCase(current.getLanguage());
            markup.addRow(
                    cb(
                            lang.displayName() + (selected ? " ✅" : ""),
                            "settings:lang:set:" + lang.code()));
        }
        markup.addRow(cb(i18n.t("menu.btn.back", current), "menu:settings"));
        render(botClient, chatId, messageId, text, markup.build());
    }

    public void handleLanguageChange(
            long chatId, Long messageId, TelegramUser tgUser, String langTag) {
        long userId = authHandler.resolveUserId(tgUser);
        Locale newLocale = i18n.setUserLocale(tgUser.id(), userId, langTag);
        String successMsg =
                i18n.t(
                        "settings.lang.success",
                        newLocale,
                        TelegramI18nService.getLanguageDisplayName(newLocale));
        botClient.answerCallbackQuery(null, successMsg, false);
        renderSettings(chatId, messageId, tgUser);
        botClient.sendMessage(chatId, successMsg, authHandler.buildReplyKeyboard(newLocale));
    }

    public void handleModeChange(long chatId, long messageId, TelegramUser tgUser, String modeStr) {
        long userId = authHandler.resolveUserId(tgUser);
        Locale loc = i18n.resolveLocale(tgUser);
        try {
            securityService.updateSecurityMode(userId, TelegramSecurityMode.fromString(modeStr));
            renderSettings(chatId, messageId, tgUser);
        } catch (IllegalStateException ex) {
            botClient.answerCallbackQuery(null, ex.getMessage(), true);
            botClient.editMessageText(
                    chatId,
                    messageId,
                    "⚠️ <b>"
                            + i18n.t("settings.pin_required_alert", loc)
                            + "</b>\n\n"
                            + ex.getMessage(),
                    kb(
                            row(cb(i18n.t("settings.btn.setup_pin", loc), "settings:begin_pin")),
                            row(cb(i18n.t("menu.btn.back", loc), "menu:settings"))));
        }
    }

    public void startPinSetupStep(long chatId, Long messageId, TelegramUser tgUser) {
        sessionService.setState(
                tgUser.id(), TelegramSessionState.Step.SETTINGS_AWAITING_NEW_PIN, null);
        Locale loc = i18n.resolveLocale(tgUser);
        String text =
                i18n.t("settings.pin_setup_title", loc)
                        + "\n"
                        + DIV
                        + "\n"
                        + i18n.t("settings.pin_setup_prompt", loc);
        render(
                botClient,
                chatId,
                messageId,
                text,
                singleRowKb(cb(i18n.t("common.btn.cancel", loc), "menu:settings")));
    }

    public void handlePinInput(long chatId, TelegramUser tgUser, String pinText) {
        long userId = authHandler.resolveUserId(tgUser);
        Locale loc = i18n.resolveLocale(tgUser);
        try {
            securityService.setTradePin(userId, pinText.trim());
            sessionService.clearState(tgUser.id());
            botClient.sendMessage(
                    chatId,
                    i18n.t("settings.pin_success", loc),
                    kb(
                            row(cb(i18n.t("settings.btn.lang_menu", loc), "menu:settings")),
                            row(cb(i18n.t("menu.btn.back", loc), "menu:main"))));
        } catch (IllegalArgumentException ex) {
            botClient.sendMessage(chatId, i18n.t("settings.pin_invalid", loc), null);
        }
    }
}
