package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.auth.service.TelegramIdentityService;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.*;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.*;
import com.surprising.gateway.provider.telegram.bot.service.*;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

@Component
public class TelegramAuthHandler {
    private final TelegramIdentityService identities;
    private final TelegramBotClient botClient;
    private final TelegramBotProperties properties;
    private final TelegramI18nService i18n;
    private final TelegramBotSecurityService securityService;
    private final ConcurrentHashMap<Long, Long> languageLoadedAt = new ConcurrentHashMap<>();

    public TelegramAuthHandler(
            TelegramIdentityService identities,
            TelegramBotClient botClient,
            TelegramBotProperties properties,
            TelegramI18nService i18n,
            TelegramBotSecurityService securityService) {
        this.identities = identities;
        this.botClient = botClient;
        this.properties = properties;
        this.i18n = i18n;
        this.securityService = securityService;
    }

    public long registerUser(TelegramUser user) {
        return identities.registerOrLogin(String.valueOf(user.id()), user.getDisplayName());
    }

    public long resolveUserId(TelegramUser tgUser) {
        long userId = identities.resolve(String.valueOf(tgUser.id()), tgUser.getDisplayName());
        long now = System.nanoTime();
        languageLoadedAt.compute(
                tgUser.id(),
                (id, loadedAt) -> {
                    if (loadedAt != null && now - loadedAt < 60_000_000_000L) return loadedAt;
                    try {
                        if (securityService != null) {
                            var settings = securityService.getSettings(userId);
                            if (settings != null)
                                i18n.primeUserLocale(id, settings.preferredLanguage());
                        }
                    } catch (RuntimeException ignored) {
                        /* 语言偏好失败不影响身份解析 */
                    }
                    return now;
                });
        if (languageLoadedAt.size() > 100_000) languageLoadedAt.clear();
        return userId;
    }

    public void sendWelcomeAndMainMenu(long chatId, TelegramUser tgUser) {
        long userId = resolveUserId(tgUser);
        Locale loc = i18n.resolveLocale(tgUser);
        String text =
                i18n.t("menu.welcome", loc)
                        + "\n\n"
                        + i18n.t("menu.current_user", loc, escapeHtml(tgUser.getDisplayName()))
                        + "\n"
                        + i18n.t("menu.account_uid", loc, userId)
                        + "\n"
                        + i18n.t("menu.telegram_id", loc, tgUser.id())
                        + "\n\n"
                        + i18n.t("menu.intro", loc);
        botClient.sendMessage(chatId, text, buildInlineKeyboard(loc));
        botClient.sendMessage(chatId, i18n.t("menu.bottom_nav_hint", loc), buildReplyKeyboard(loc));
    }

    public void renderMainMenu(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = resolveUserId(tgUser);
        Locale loc = i18n.resolveLocale(tgUser);
        String text =
                i18n.t("menu.welcome", loc)
                        + "\n\n"
                        + i18n.t("menu.current_user", loc, escapeHtml(tgUser.getDisplayName()))
                        + " ("
                        + i18n.t("menu.account_uid", loc, userId)
                        + ")\n\n"
                        + i18n.t("menu.intro", loc);
        render(botClient, chatId, messageId, text, buildInlineKeyboard(loc));
    }

    public TelegramReplyKeyboardMarkup buildReplyKeyboard(Locale loc) {
        return TelegramReplyKeyboardMarkup.builder()
                .addRow(btn(loc, "menu.btn.assets"), btn(loc, "menu.btn.market"))
                .addRow(
                        btn(loc, "menu.btn.positions"),
                        btn(loc, "menu.btn.orders"),
                        btn(loc, "menu.btn.trade"))
                .addRow(
                        btn(loc, "menu.btn.deposit"),
                        btn(loc, "menu.btn.withdraw"),
                        btn(loc, "menu.btn.transfer"))
                .addRow(
                        btn(loc, "menu.btn.kol"),
                        TelegramKeyboardButton.webApp(
                                i18n.t("menu.open_miniapp_btn", loc), properties.getWebappUrl()))
                .build();
    }

    public TelegramInlineKeyboardMarkup buildInlineKeyboard(Locale loc) {
        return kb(
                row(
                        cb(i18n.t("menu.btn.assets", loc), "menu:assets"),
                        cb(i18n.t("menu.btn.positions", loc), "menu:positions")),
                row(
                        cb(i18n.t("menu.btn.market", loc), "menu:market"),
                        cb(i18n.t("menu.btn.orders", loc), "menu:orders"),
                        cb(i18n.t("menu.btn.trade", loc), "menu:trade")),
                row(
                        cb(i18n.t("menu.btn.deposit", loc), "menu:deposit"),
                        cb(i18n.t("menu.btn.withdraw", loc), "menu:withdraw"),
                        cb(i18n.t("menu.btn.transfer", loc), "menu:transfer")),
                row(
                        cb(i18n.t("menu.btn.kol", loc), "kol:dashboard"),
                        cb(i18n.t("menu.btn.settings", loc), "menu:settings")),
                row(webApp(i18n.t("menu.open_miniapp_btn", loc), properties.getWebappUrl())));
    }

    private TelegramKeyboardButton btn(Locale loc, String key) {
        return TelegramKeyboardButton.text(i18n.t(key, loc));
    }

    private static String escapeHtml(String text) {
        return text == null
                ? ""
                : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
