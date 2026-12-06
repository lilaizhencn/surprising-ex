package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.*;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.stereotype.Service;

@Service
public class TelegramI18nService {
    private static final Logger log = LoggerFactory.getLogger(TelegramI18nService.class);

    public record SupportedLanguage(String code, String displayName, Locale locale) {}

    public static final List<SupportedLanguage> SUPPORTED_LANGUAGES =
            List.of(
                    new SupportedLanguage("zh_CN", "🇨🇳 简体中文", Locale.SIMPLIFIED_CHINESE),
                    new SupportedLanguage("en", "🇺🇸 English", Locale.ENGLISH),
                    new SupportedLanguage("ru", "🇷🇺 Русский", Locale.forLanguageTag("ru")));
    private final ResourceBundleMessageSource messageSource;
    private final TelegramBotSecurityService securityService;
    private final Map<Long, Locale> preferredLocaleCache = new ConcurrentHashMap<>();

    public TelegramI18nService(TelegramBotSecurityService securityService) {
        this.securityService = securityService;
        this.messageSource = new ResourceBundleMessageSource();
        this.messageSource.setBasenames("i18n/telegram_messages");
        this.messageSource.setDefaultEncoding(StandardCharsets.UTF_8.name());
        this.messageSource.setFallbackToSystemLocale(false);
        this.messageSource.setDefaultLocale(Locale.ENGLISH);
    }

    public Locale resolveLocale(TelegramUser tgUser) {
        if (tgUser == null) return Locale.ENGLISH;
        Locale cached = preferredLocaleCache.get(tgUser.id());
        return cached != null ? cached : detectLocaleFromCode(tgUser.languageCode());
    }

    public void primeUserLocale(long telegramId, String preferredLangCode) {
        if (Guards.isBlank(preferredLangCode)) return;
        Locale loc = parseSupportedLocale(preferredLangCode);
        if (loc != null) preferredLocaleCache.put(telegramId, loc);
    }

    public Locale setUserLocale(long telegramId, long userId, String langTag) {
        Locale locale = parseSupportedLocale(langTag);
        if (locale == null) locale = Locale.ENGLISH;
        preferredLocaleCache.put(telegramId, locale);
        try {
            if (securityService != null && userId > 0)
                securityService.updatePreferredLanguage(userId, toLanguageTag(locale));
        } catch (Exception ex) {
            log.warn(
                    "Failed to persist user telegram language preference: userId={}, error={}",
                    userId,
                    ex.getMessage());
        }
        return locale;
    }

    public String t(String key, Locale locale, Object... args) {
        Locale target = locale != null ? locale : Locale.ENGLISH;
        Object[] sanitized =
                (args == null || args.length == 0)
                        ? args
                        : Arrays.stream(args)
                                .map(a ->
                                        (a instanceof Long || a instanceof Integer)
                                                ? String.valueOf(a)
                                                : a)
                                .toArray();
        try {
            String msg = messageSource.getMessage(key, sanitized, target);
            if (msg != null) return msg;
        } catch (Exception ignored) {
        }
        if (sanitized != null && sanitized.length > 0) {
            try {
                return MessageFormat.format(key, sanitized);
            } catch (Exception ignored) {
            }
        }
        return key;
    }

    public String t(String key, TelegramUser tgUser, Object... args) {
        return t(key, resolveLocale(tgUser), args);
    }

    public List<SupportedLanguage> getSupportedLanguages() {
        return SUPPORTED_LANGUAGES;
    }

    public static Locale detectLocaleFromCode(String code) {
        Locale parsed = parseSupportedLocale(code);
        return parsed != null ? parsed : Locale.ENGLISH;
    }

    public static Locale parseSupportedLocale(String langTag) {
        if (langTag == null) return null;
        String norm = langTag.toLowerCase(Locale.ROOT).replace("-", "_").trim();
        if (norm.startsWith("zh")) return Locale.SIMPLIFIED_CHINESE;
        if (norm.startsWith("ru")) return Locale.forLanguageTag("ru");
        return Locale.ENGLISH;
    }

    public static String toLanguageTag(Locale locale) {
        if (locale == null) return "en";
        if (Locale.SIMPLIFIED_CHINESE.equals(locale) || "zh".equalsIgnoreCase(locale.getLanguage()))
            return "zh_CN";
        return "ru".equalsIgnoreCase(locale.getLanguage()) ? "ru" : "en";
    }

    public static String getLanguageDisplayName(Locale locale) {
        return SUPPORTED_LANGUAGES.stream()
                .filter(l -> l.locale().getLanguage().equalsIgnoreCase(locale.getLanguage()))
                .map(SupportedLanguage::displayName)
                .findFirst()
                .orElseGet(locale::getDisplayLanguage);
    }
}
