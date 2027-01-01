package com.surprising.gateway.provider.notification.service;

import com.surprising.gateway.provider.notification.model.NotificationModels.NotificationPreference;
import com.surprising.gateway.provider.social.SocialBindingRepository;
import com.surprising.gateway.provider.social.SocialProvider;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/** Telegram 实时通知投递服务（与 PushDispatcher 统一闭环，支持自动检测 Bot 被屏蔽）。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class TelegramNotificationService {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("UTC"));

    private final SocialBindingRepository bindingRepository;
    private final NotificationPreferenceService preferenceService;
    private final TelegramBotClient telegramBotClient;

    @Async
    public void dispatchAsync(
            long userId,
            NotificationPreference preference,
            String category,
            String title,
            String body) {
        if (!telegramBotClient.isConfigured()) return;
        if (!preferenceService.isChannelEnabled(preference, category, "TELEGRAM")) return;
        var bindingOpt =
                bindingRepository.findActiveByUserAndProvider(userId, SocialProvider.TELEGRAM);
        if (bindingOpt.isEmpty()) return;
        var binding = bindingOpt.get();
        if (binding.telegramChatId() == null || binding.telegramChatId() <= 0 || binding.botBlocked()) {
            return;
        }
        String html = formatNotificationHtml(category, title, body);
        var outcome = telegramBotClient.sendHtml(binding.telegramChatId(), html);
        if (!outcome.accepted() && outcome.error() != null) {
            String err = outcome.error().toLowerCase();
            if (err.contains("403") || err.contains("blocked") || err.contains("deactivated")) {
                bindingRepository.markBotBlocked(userId, true, Instant.now());
                log.info("Marked Telegram bot blocked for userId={}", userId);
            } else {
                log.warn(
                        "Telegram notification delivery failed userId={} category={}: {}",
                        userId,
                        category,
                        outcome.error());
            }
        }
    }

    public Map<String, Object> sendTestNotification(long userId) {
        if (!telegramBotClient.isConfigured()) {
            return Map.of("sent", false, "reason", "Telegram Bot 暂未配置");
        }
        var bindingOpt =
                bindingRepository.findActiveByUserAndProvider(userId, SocialProvider.TELEGRAM);
        if (bindingOpt.isEmpty()
                || bindingOpt.get().telegramChatId() == null
                || bindingOpt.get().telegramChatId() <= 0) {
            return Map.of("sent", false, "reason", "请先绑定 Telegram 账号并向 Bot 发送 /start");
        }
        var binding = bindingOpt.get();
        String html =
                formatNotificationHtml(
                        "SECURITY",
                        "Telegram 通知测试成功",
                        "您的账号已成功接入实时通知通道，后续将按您在用户中心的偏好配置推送交易、风控与安全提醒。");
        var outcome = telegramBotClient.sendHtml(binding.telegramChatId(), html);
        if (outcome.accepted()) {
            if (binding.botBlocked()) {
                bindingRepository.markBotBlocked(userId, false, Instant.now());
            }
            return Map.of("sent", true);
        }
        String err = outcome.error() == null ? "发送失败" : outcome.error();
        if (err.toLowerCase().contains("403") || err.toLowerCase().contains("blocked")) {
            bindingRepository.markBotBlocked(userId, true, Instant.now());
            return Map.of("sent", false, "reason", "Bot 已被屏蔽，请在 Telegram 中解除屏蔽并重新发送 /start");
        }
        return Map.of("sent", false, "reason", "测试消息发送失败，请稍后重试");
    }

    private static String formatNotificationHtml(String category, String title, String body) {
        String badge =
                switch (category == null ? "" : category.toUpperCase()) {
                    case "SECURITY" -> "🛡️";
                    case "LIQUIDATION", "FUNDING" -> "⚠️";
                    case "ACCOUNT", "ASSET_TRANSFER" -> "💰";
                    case "TRADING", "TRADING_FILL" -> "⚡";
                    case "C2C", "C2C_ORDER" -> "🤝";
                    case "MARKET", "MARKET_VOLATILITY" -> "📈";
                    case "KYC", "KYC_STATUS" -> "🪪";
                    default -> "🔔";
                };
        return badge
                + " <b>"
                + escapeHtml(title == null ? "系统通知" : title)
                + "</b>\n\n"
                + escapeHtml(body == null ? "" : body)
                + "\n\n<i>"
                + TIME_FMT.format(Instant.now())
                + " UTC</i>";
    }

    private static String escapeHtml(String raw) {
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
