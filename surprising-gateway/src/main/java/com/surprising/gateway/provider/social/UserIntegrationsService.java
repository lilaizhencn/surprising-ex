package com.surprising.gateway.provider.social;

import com.surprising.gateway.provider.auth.repository.GatewayUserMfaRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.repository.GatewayUserSecuritySceneRepository;
import com.surprising.gateway.provider.social.UserIntegrationsRepository.*;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.*;
import com.surprising.trading.api.utils.Guards;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 第三方平台深度生态集成服务（Telegram 审批/MiniApp/社群 + Google 报表/日历 + X 分享/KOL/任务）。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class UserIntegrationsService {
    private static final Duration APPROVAL_TTL = Duration.ofMinutes(5);
    private static final DateTimeFormatter ICS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter CSV_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private final UserIntegrationsRepository repository;
    private final SocialBindingRepository bindingRepository;
    private final GatewayUserRepository userRepository;
    private final GatewayUserMfaRepository mfaRepository;
    private final GatewayUserSecuritySceneRepository securitySceneRepository;
    private final SocialOAuthProperties oauthProperties;
    private final TelegramBotProperties telegramBotProperties;
    private final TelegramBotClient telegramBotClient;

    public Map<String, Object> summary(long userId) {
        var bindings = bindingRepository.findActiveByUserId(userId);
        Map<String, SocialBindingModels.SocialBinding> byProvider = new HashMap<>();
        for (var b : bindings) {
            byProvider.put(b.provider(), b);
        }
        var tg = byProvider.get(SocialProvider.TELEGRAM.name());
        var google = byProvider.get(SocialProvider.GOOGLE.name());
        var x = byProvider.get(SocialProvider.X.name());

        boolean tgReady = tg != null && tg.telegramChatId() != null && tg.telegramChatId() > 0;
        String botUsername =
                Guards.hasText(telegramBotProperties.getUsername())
                        ? telegramBotProperties.getUsername().replaceFirst("^@", "")
                        : "surprising_ex_bot";
        String miniAppUrl =
                Guards.hasText(telegramBotProperties.getWebappUrl())
                        ? telegramBotProperties.getWebappUrl()
                        : "https://t.me/" + botUsername;

        String inviteCode = repository.findAffiliateInviteCode(userId).orElse("");
        String base = oauthProperties.getFrontendBaseUrl().replaceAll("/+$", "");
        String referralUrl =
                Guards.hasText(inviteCode) ? base + "/affiliate?invite=" + inviteCode : base;
        String shareText =
                "Trading spot, perpetuals & options on AETERN with institutional liquidity. Join via my link:";
        String xIntentUrl =
                "https://twitter.com/intent/tweet?text="
                        + enc(shareText)
                        + "&url="
                        + enc(referralUrl);

        List<UpcomingExpiryRow> expiries = repository.upcomingExpiries(5);
        List<Map<String, Object>> calendarEvents =
                expiries.stream()
                        .map(
                                e -> {
                                    Instant end = e.expiryTime().plus(Duration.ofHours(1));
                                    String dates =
                                            ICS_FMT.format(e.expiryTime())
                                                    + "/"
                                                    + ICS_FMT.format(end);
                                    String title = "AETERN " + e.symbol() + " Expiry";
                                    String gcalUrl =
                                            "https://calendar.google.com/calendar/render?action=TEMPLATE&text="
                                                    + enc(title)
                                                    + "&dates="
                                                    + enc(dates)
                                                    + "&details="
                                                    + enc(
                                                            "Contract expiry reminder ("
                                                                    + e.contractType()
                                                                    + ") on "
                                                                    + base);
                                    return Map.<String, Object>of(
                                            "symbol",
                                            e.symbol(),
                                            "contractType",
                                            e.contractType(),
                                            "expiryTime",
                                            e.expiryTime().toString(),
                                            "googleCalendarUrl",
                                            gcalUrl);
                                })
                        .toList();

        return Map.of(
                "securityScore",
                computeSecurityScore(userId, byProvider),
                "telegram",
                Map.of(
                        "bound",
                        tgReady,
                        "botUsername",
                        botUsername,
                        "miniAppUrl",
                        miniAppUrl,
                        "recentApprovals",
                        repository.recentApprovals(userId, 5)),
                "google",
                Map.of(
                        "bound",
                        google != null,
                        "upcomingExpiries",
                        calendarEvents),
                "x",
                Map.of(
                        "bound",
                        x != null,
                        "username",
                        x != null && x.username() != null ? x.username() : "",
                        "kolEligible",
                        x != null,
                        "inviteCode",
                        inviteCode,
                        "referralUrl",
                        referralUrl,
                        "shareIntentUrl",
                        xIntentUrl));
    }

    /** 基于真实账户安全配置实时计算账户安全分（0–100）。 */
    public Map<String, Object> computeSecurityScore(long userId) {
        var bindings = bindingRepository.findActiveByUserId(userId);
        Map<String, SocialBindingModels.SocialBinding> byProvider = new HashMap<>();
        for (var b : bindings) {
            byProvider.put(b.provider(), b);
        }
        return computeSecurityScore(userId, byProvider);
    }

    private Map<String, Object> computeSecurityScore(
            long userId, Map<String, SocialBindingModels.SocialBinding> byProvider) {
        boolean emailBound =
                userRepository
                        .find(userId)
                        .map(u -> Guards.hasText(u.email()))
                        .orElse(false);
        boolean totpEnabled =
                mfaRepository
                        .find(userId)
                        .map(m -> m.enabled() && m.verifiedAt() != null)
                        .orElse(false);
        Set<String> enabledScenes = new HashSet<>();
        for (var s : securitySceneRepository.find(userId)) {
            if (s.enabled()) {
                enabledScenes.add(s.sceneCode().toUpperCase(Locale.ROOT));
            }
        }
        boolean loginProtected = enabledScenes.contains("LOGIN");
        boolean whitelistEnabled = enabledScenes.contains("WHITELIST");
        var tg = byProvider.get(SocialProvider.TELEGRAM.name());
        boolean tgReady = tg != null && tg.telegramChatId() != null && tg.telegramChatId() > 0;
        boolean googleBound = byProvider.containsKey(SocialProvider.GOOGLE.name());

        List<Map<String, Object>> items =
                List.of(
                        scoreItem(
                                "EMAIL",
                                "邮箱验证",
                                "Email verified",
                                15,
                                emailBound,
                                "/account/security"),
                        scoreItem(
                                "TOTP_MFA",
                                "身份验证器 (2FA)",
                                "Authenticator (2FA)",
                                25,
                                totpEnabled,
                                "/account/security"),
                        scoreItem(
                                "LOGIN_PROTECTION",
                                "登录二次验证",
                                "Login verification",
                                15,
                                loginProtected,
                                "/account/security"),
                        scoreItem(
                                "WITHDRAWAL_WHITELIST",
                                "提现白名单保护",
                                "Withdrawal allowlist",
                                15,
                                whitelistEnabled,
                                "/account/security"),
                        scoreItem(
                                "TELEGRAM_ALERT",
                                "Telegram 实时告警",
                                "Telegram security alerts",
                                15,
                                tgReady,
                                "/user/profile"),
                        scoreItem(
                                "GOOGLE_BIND",
                                "Google 账号绑定",
                                "Google account linked",
                                15,
                                googleBound,
                                "/user/profile"));

        int score = 0;
        int completedCount = 0;
        for (var item : items) {
            if (Boolean.TRUE.equals(item.get("completed"))) {
                score += (Integer) item.get("weight");
                completedCount++;
            }
        }
        String level = score >= 80 ? "HIGH" : score >= 50 ? "MEDIUM" : "LOW";
        return Map.of(
                "score",
                score,
                "maxScore",
                100,
                "level",
                level,
                "completedCount",
                completedCount,
                "totalCount",
                items.size(),
                "items",
                items);
    }

    private static Map<String, Object> scoreItem(
            String code,
            String titleZh,
            String titleEn,
            int weight,
            boolean completed,
            String actionPath) {
        return Map.of(
                "code",
                code,
                "titleZh",
                titleZh,
                "titleEn",
                titleEn,
                "weight",
                weight,
                "completed",
                completed,
                "actionPath",
                actionPath);
    }

    /** 发起一条 Telegram 交互式审批请求（带批准/拒绝 Inline 按钮）。 */
    public Map<String, Object> requestTelegramApproval(
            long userId, String actionType, String summary) {
        if (!telegramBotClient.isConfigured()) {
            return Map.of("sent", false, "reason", "Telegram Bot 暂未配置");
        }
        var tgOpt = bindingRepository.findActiveByUserAndProvider(userId, SocialProvider.TELEGRAM);
        if (tgOpt.isEmpty()
                || tgOpt.get().telegramChatId() == null
                || tgOpt.get().telegramChatId() <= 0) {
            return Map.of("sent", false, "reason", "请先绑定 Telegram 账号");
        }
        Instant now = Instant.now();
        String safeAction = Guards.isBlank(actionType) ? "TEST_APPROVAL" : actionType.trim().toUpperCase(Locale.ROOT);
        String safeSummary =
                Guards.isBlank(summary)
                        ? "高危操作二次确认测试（5 分钟内有效）"
                        : summary.trim();
        var record =
                repository.createApproval(
                        userId, safeAction, safeSummary, now, now.plus(APPROVAL_TTL));
        TelegramInlineKeyboardMarkup kb =
                new TelegramInlineKeyboardMarkup(
                        List.of(
                                List.of(
                                        new TelegramInlineKeyboardButton(
                                                "✅ 批准",
                                                "approval:approve:" + record.approvalId(),
                                                null,
                                                null),
                                        new TelegramInlineKeyboardButton(
                                                "❌ 拒绝",
                                                "approval:reject:" + record.approvalId(),
                                                null,
                                                null))));
        String msg =
                "🔐 <b>操作审批确认</b>\n\n"
                        + "类型：<code>"
                        + escapeHtml(safeAction)
                        + "</code>\n"
                        + "内容："
                        + escapeHtml(safeSummary)
                        + "\n\n请在 5 分钟内点击下方按钮确认：";
        boolean sent = telegramBotClient.sendMessage(tgOpt.get().telegramChatId(), msg, kb);
        if (!sent) {
            return Map.of("sent", false, "reason", "审批消息发送失败，请检查是否屏蔽了 Bot");
        }
        return Map.of("sent", true, "approval", record);
    }

    public Optional<TelegramApprovalRecord> getApproval(long userId, String approvalId) {
        return repository.findApproval(approvalId).filter(r -> r.userId() == userId);
    }

    /** Telegram Bot 回调处理：用户点击 Inline 批准或拒绝按钮。 */
    public String handleTelegramApprovalCallback(long tgUserId, String approvalId, boolean approve) {
        var ownerOpt =
                bindingRepository.findOwnerByProviderUid(
                        SocialProvider.TELEGRAM, String.valueOf(tgUserId));
        if (ownerOpt.isEmpty()) {
            return "⚠️ 未找到关联的交易所账号，请重新绑定。";
        }
        var decided =
                repository.decideApproval(approvalId, ownerOpt.get(), approve, Instant.now());
        if (decided.isEmpty()) {
            return "⏳ 该审批请求已处理或已过期。";
        }
        var rec = decided.get();
        return approve
                ? "✅ <b>已批准操作</b>\n\n内容：" + escapeHtml(rec.summary())
                : "❌ <b>已拒绝操作</b>\n\n内容：" + escapeHtml(rec.summary());
    }

    public Map<String, Object> claimTask(long userId, String taskCode) {
        String code = taskCode == null ? "" : taskCode.trim().toUpperCase(Locale.ROOT);
        var bindings = bindingRepository.findActiveByUserId(userId);
        Map<String, SocialBindingModels.SocialBinding> byProvider = new HashMap<>();
        for (var b : bindings) {
            byProvider.put(b.provider(), b);
        }
        String reward =
                switch (code) {
                    case "BIND_TELEGRAM" -> {
                        var tg = byProvider.get(SocialProvider.TELEGRAM.name());
                        Guards.rejectStateIf(
                                tg == null || tg.telegramChatId() == null, "请先完成 Telegram 绑定");
                        yield "安全积分 +20";
                    }
                    case "BIND_GOOGLE" -> {
                        Guards.rejectStateIf(
                                !byProvider.containsKey(SocialProvider.GOOGLE.name()),
                                "请先完成 Google 绑定");
                        yield "安全积分 +20";
                    }
                    case "BIND_X" -> {
                        Guards.rejectStateIf(
                                !byProvider.containsKey(SocialProvider.X.name()),
                                "请先完成 X (Twitter) 绑定");
                        yield "KOL 认证资格";
                    }
                    case "SHARE_X_REFERRAL" -> "返佣成长徽章";
                    default -> throw new IllegalArgumentException("不支持的任务代码: " + code);
                };
        repository.completeTask(userId, code, reward, Instant.now());
        return Map.of("claimed", true, "taskCode", code, "rewardLabel", reward);
    }

    public String buildStatementCsv(long userId, int days) {
        List<LedgerCsvRow> rows = repository.exportLedgerRows(userId, days);
        StringBuilder sb = new StringBuilder("\uFEFF");
        sb.append("Time (UTC),Asset,Amount Units,Balance After Units,Type,Reference\n");
        for (LedgerCsvRow r : rows) {
            sb.append(csvCell(r.createdAt() == null ? "" : CSV_FMT.format(r.createdAt())))
                    .append(',')
                    .append(csvCell(r.asset()))
                    .append(',')
                    .append(csvCell(r.amountUnits()))
                    .append(',')
                    .append(csvCell(r.balanceAfterUnits()))
                    .append(',')
                    .append(csvCell(r.referenceType()))
                    .append(',')
                    .append(csvCell(r.referenceId()))
                    .append('\n');
        }
        return sb.toString();
    }

    public String buildExpiryCalendarIcs() {
        List<UpcomingExpiryRow> rows = repository.upcomingExpiries(20);
        StringBuilder sb = new StringBuilder();
        sb.append("BEGIN:VCALENDAR\r\n")
                .append("VERSION:2.0\r\n")
                .append("PRODID:-//AETERN Exchange//Contract Expiries//EN\r\n");
        for (UpcomingExpiryRow r : rows) {
            Instant end = r.expiryTime().plus(Duration.ofHours(1));
            sb.append("BEGIN:VEVENT\r\n")
                    .append("UID:")
                    .append(r.symbol())
                    .append("-")
                    .append(r.expiryTime().getEpochSecond())
                    .append("@aetern.exchange\r\n")
                    .append("DTSTAMP:")
                    .append(ICS_FMT.format(Instant.now()))
                    .append("\r\n")
                    .append("DTSTART:")
                    .append(ICS_FMT.format(r.expiryTime()))
                    .append("\r\n")
                    .append("DTEND:")
                    .append(ICS_FMT.format(end))
                    .append("\r\n")
                    .append("SUMMARY:AETERN ")
                    .append(r.symbol())
                    .append(" Expiry (")
                    .append(r.contractType())
                    .append(")\r\n")
                    .append("END:VEVENT\r\n");
        }
        sb.append("END:VCALENDAR\r\n");
        return sb.toString();
    }

    private static Map<String, Object> taskView(
            String code,
            String titleZh,
            String titleEn,
            String rewardLabel,
            boolean eligible,
            boolean completed) {
        return Map.of(
                "taskCode",
                code,
                "titleZh",
                titleZh,
                "titleEn",
                titleEn,
                "rewardLabel",
                rewardLabel,
                "eligible",
                eligible,
                "completed",
                completed);
    }

    private static String csvCell(String raw) {
        if (raw == null) return "";
        if (raw.contains(",") || raw.contains("\"") || raw.contains("\n")) {
            return "\"" + raw.replace("\"", "\"\"") + "\"";
        }
        return raw;
    }

    private static String escapeHtml(String raw) {
        return raw == null
                ? ""
                : raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
