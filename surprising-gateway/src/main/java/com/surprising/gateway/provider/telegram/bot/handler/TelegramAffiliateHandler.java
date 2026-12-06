package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.affiliate.model.AffiliateModels;
import com.surprising.affiliate.repository.AffiliateRepository;
import com.surprising.affiliate.service.AffiliateService;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.service.*;
import com.surprising.trading.api.utils.Guards;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Telegram KOL / 推广合伙人与返佣入口处理器。只读视图渲染委派给 {@link TelegramAffiliateViewRenderer}。 */
@Slf4j
@Component
public class TelegramAffiliateHandler {
    private final AffiliateService affiliateService;
    private final AffiliateRepository affiliateRepository;
    private final TelegramAuthHandler authHandler;
    private final TelegramSessionService sessionService;
    private final TelegramBotClient botClient;
    private final TelegramBotProperties properties;
    private final TelegramAffiliateViewRenderer viewRenderer;

    @Autowired
    public TelegramAffiliateHandler(
            @Autowired(required = false) AffiliateService affiliateService,
            @Autowired(required = false) AffiliateRepository affiliateRepository,
            TelegramAuthHandler authHandler,
            TelegramSessionService sessionService,
            TelegramQrCodeService qrCodeService,
            TelegramBotClient botClient,
            TelegramBotProperties properties) {
        this.affiliateService = affiliateService;
        this.affiliateRepository = affiliateRepository;
        this.authHandler = authHandler;
        this.sessionService = sessionService;
        this.botClient = botClient;
        this.properties = properties;
        this.viewRenderer =
                new TelegramAffiliateViewRenderer(
                        affiliateService, authHandler, qrCodeService, botClient);
    }

    public String getOrCreateInviteCode(long userId) {
        if (affiliateService != null) {
            try {
                AffiliateModels.Profile profile = affiliateService.register(userId, null);
                if (profile != null && Guards.hasText(profile.inviteCode()))
                    return profile.inviteCode();
            } catch (Exception ex) {
                log.warn(
                        "Failed to resolve affiliate profile invite code for user {}: {}",
                        userId,
                        ex.getMessage());
            }
        }
        if (affiliateRepository != null) {
            try {
                List<AffiliateModels.Invitation> list = affiliateRepository.invitations(userId);
                if (list != null && !list.isEmpty()) return list.get(0).code();
                String token = randomToken();
                affiliateRepository.createInvitation(token, userId, null, 100000);
                return token;
            } catch (Exception ex) {
                log.warn(
                        "Failed to get/create invite code from repository for user {}: {}",
                        userId,
                        ex.getMessage());
            }
        }
        return "SURP" + String.format(Locale.ROOT, "%06d", userId % 1000000);
    }

    public String buildTelegramDeepLink(String inviteCode) {
        String botName =
                (properties != null && Guards.hasText(properties.getUsername()))
                        ? properties.getUsername()
                        : "surprising_ex_bot";
        return "https://t.me/" + botName + "?start=aff_" + inviteCode;
    }

    public String buildRegistrationInviteLink(String inviteCode) {
        String baseUrl =
                (properties != null && Guards.hasText(properties.getWebappUrl()))
                        ? properties.getWebappUrl().trim().replaceAll("/+$", "")
                        : "https://app.surprising.exchange";
        return baseUrl
                + "/auth/register?invite="
                + URLEncoder.encode(inviteCode, StandardCharsets.UTF_8);
    }

    public void renderKolDashboard(long chatId, Long messageId, TelegramUser tgUser) {
        String inviteCode = getOrCreateInviteCode(authHandler.resolveUserId(tgUser));
        viewRenderer.renderKolDashboard(
                chatId, messageId, tgUser, inviteCode, buildTelegramDeepLink(inviteCode));
    }

    public void renderHierarchy(long chatId, Long messageId, TelegramUser tgUser) {
        viewRenderer.renderHierarchy(chatId, messageId, tgUser);
    }

    public void renderTeamMembers(long chatId, Long messageId, TelegramUser tgUser) {
        viewRenderer.renderTeamMembers(chatId, messageId, tgUser);
    }

    public void renderMemberDetail(
            long chatId, Long messageId, TelegramUser tgUser, long memberUserId) {
        viewRenderer.renderMemberDetail(chatId, messageId, tgUser, memberUserId);
    }

    public void executeSetShare(
            long chatId, long messageId, TelegramUser tgUser, long memberUserId, int ppm) {
        long userId = authHandler.resolveUserId(tgUser);
        String errorMsg = null;
        boolean ok = false;
        if (affiliateService != null) {
            try {
                affiliateService.share(userId, memberUserId, ppm);
                ok = true;
            } catch (Exception ex) {
                errorMsg = ex.getMessage();
                log.warn(
                        "Failed to set share for user {} to child {}: {}",
                        userId,
                        memberUserId,
                        errorMsg);
            }
        }
        if (ok) {
            botClient.answerCallbackQuery(
                    null,
                    String.format(
                            Locale.ROOT,
                            "已成功将 UID %d 的分成比例设为 %.1f%%！",
                            memberUserId,
                            ppm / 10000.0),
                    true);
            renderMemberDetail(chatId, messageId, tgUser, memberUserId);
        } else {
            botClient.editMessageText(
                    chatId,
                    messageId,
                    "❌ <b>设置分成比例未成功:</b> " + errMsg(errorMsg, "该用户尚未接受邀请或不是直属下级") + "\n\n请核对后重试。",
                    singleRowKb(cb("👥 返回成员列表", "kol:members")));
        }
    }

    public void startCustomShareInput(
            long chatId, Long messageId, TelegramUser tgUser, long memberUserId) {
        startStep(
                sessionService,
                tgUser.id(),
                TelegramSessionState.Step.KOL_AWAITING_CUSTOM_SHARE,
                Map.of("targetMemberId", memberUserId),
                5);
        String text =
                """
                ✏️ <b>输入自定义分成比例</b>
                %s
                目标成员: <code>UID %d</code>

                请直接在聊天框中回复您希望分配给该下级的百分比（整数 0 到 80）：
                <i>例如：回复 <code>15</code> 表示分配 15%% 佣金给该成员。</i>\
                """
                        .formatted(DIV_LONG, memberUserId);
        render(
                botClient,
                chatId,
                messageId,
                text,
                singleRowKb(cb("❌ 取消返回", "kol:member:" + memberUserId)));
    }

    public void handleCustomShareInput(
            long chatId, TelegramUser tgUser, String text, TelegramSessionState state) {
        long memberUserId = ((Number) state.getData().get("targetMemberId")).longValue();
        int pct;
        try {
            pct = Integer.parseInt(text.trim().replace("%", ""));
            if (pct < 0 || pct > 80) {
                botClient.sendMessage(chatId, "❌ 分成百分比必须在 0 到 80 之间，请重新输入（例如 25）：", null);
                return;
            }
        } catch (Exception ex) {
            botClient.sendMessage(chatId, "❌ 格式无效，请输入 0-80 之间的纯整数：", null);
            return;
        }
        sessionService.clearState(tgUser.id());
        executeSetShare(chatId, 0L, tgUser, memberUserId, pct * 10000);
    }

    public void renderCreateCustomInvitation(long chatId, Long messageId, TelegramUser tgUser) {
        String text =
                """
                ➕ <b>创建指定返现比例的专属邀请码</b>
                %s
                为了方便您在不同社群和渠道做精细化营销，您可以为不同渠道创建不同的邀请码：

                • <b>0%% 返现码</b>: 佣金 100%% 自留，适合普通散客推广
                • <b>10%% 返现码</b>: 给好友返现 10%%，自留 90%%，高转化黄金比例
                • <b>20%% 返现码</b>: 给好友返现 20%%，适合重点渠道合伙人
                • <b>30%% 返现码</b>: 超高让利，专用于大客户挖角与渠道置换

                👇 请选择您要创建的邀请码让利比例：\
                """
                        .formatted(DIV_LONG);
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb("0% 返现 (自留 100%)", "kol:do_create_code:0"),
                                cb("10% 返现 (推荐黄金档)", "kol:do_create_code:100000")),
                        row(
                                cb("20% 返现 (渠道合伙人)", "kol:do_create_code:200000"),
                                cb("30% 返现 (超高让利档)", "kol:do_create_code:300000")),
                        row(cb("📊 返回推广看板", "kol:dashboard"), backMain())));
    }

    public void executeCreateCustomInvitation(
            long chatId, Long messageId, TelegramUser tgUser, int sharePpm) {
        long userId = authHandler.resolveUserId(tgUser);
        String token = randomToken();
        if (affiliateRepository != null) {
            try {
                affiliateRepository.createInvitation(token, userId, null, sharePpm);
            } catch (Exception ex) {
                log.warn("Create invitation error: {}", ex.getMessage());
            }
        }
        String deepLink = buildTelegramDeepLink(token);
        String pctStr = String.format(Locale.ROOT, "%.1f%%", sharePpm / 10000.0);
        String text =
                """
                🎉 <b>专属渠道邀请码创建成功！</b>
                %s
                🔑 <b>邀请码:</b> <code>%s</code>
                🎁 <b>好友返现比例:</b> <code>%s</code>

                📲 <b>专属 Telegram 直达链接:</b>
                <code>%s</code>

                💡 您可以将此链接配置给对应渠道的合伙人或社群！\
                """
                        .formatted(DIV_LONG, token, pctStr, deepLink);
        String shareText = "🔥 Surprising 顶级交易体验！点击专属通道，立享 " + pctStr + " 手续费返现！";
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                url(
                                        "🚀 一键分享到 TG 群组",
                                        TelegramAffiliateViewRenderer.shareUrl(
                                                deepLink, shareText))),
                        row(cb("🖼 生成此码海报", "kol:poster"), cb("➕ 继续创建新码", "kol:create_code")),
                        row(cb("📊 返回推广看板", "kol:dashboard"))));
    }

    public void renderReferralPoster(long chatId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        String code = getOrCreateInviteCode(userId);
        viewRenderer.renderReferralPoster(
                chatId,
                userId,
                code,
                buildRegistrationInviteLink(code),
                buildTelegramDeepLink(code));
    }

    public void handleDeepLinkInvitation(long chatId, TelegramUser tgUser, String inviteCode) {
        long userId = authHandler.resolveUserId(tgUser);
        boolean acceptOk = false;
        if (affiliateService != null && Guards.hasText(inviteCode)) {
            try {
                affiliateService.register(userId, null);
                affiliateService.accept(userId, inviteCode.trim());
                acceptOk = true;
                log.info("Successfully bound user {} to inviter with code {}", userId, inviteCode);
            } catch (Exception ex) {
                log.info("Invitation acceptance notice for user {}: {}", userId, ex.getMessage());
            }
        }
        String welcome =
                acceptOk
                        ? """
                        🎉 <b>合伙人特权已激活！</b>
                        %s
                        👤 <b>您的账户 UID:</b> <code>%d</code>
                        🔑 <b>专属邀请码:</b> <code>%s</code>

                        恭喜您！您已通过官方 VIP 合伙人专属通道加入，已为您<b>永久激活交易手续费自动返现特权</b>！

                        您可随时通过下方菜单开始<b>充值、查看实时行情、快捷开平仓或打开 Mini App 专业终端</b>。\
                        """
                                .formatted(DIV_LONG, userId, inviteCode)
                        : """
                        👋 <b>欢迎回到 Surprising 交易平台！</b>
                        %s
                        👤 <b>您的账户 UID:</b> <code>%d</code>

                        💡 <i>提示: 您已是平台认证用户（UID: %d），无需重复绑定。</i>

                        您可随时通过下方菜单开始<b>充值、查看实时行情、快捷开平仓或管理您的推广团队</b>。\
                        """
                                .formatted(DIV_LONG, userId, userId);
        authHandler.sendWelcomeAndMainMenu(chatId, tgUser);
        botClient.sendMessage(chatId, welcome, null);
    }

    private static String randomToken() {
        return UUID.randomUUID()
                .toString()
                .replace("-", "")
                .substring(0, 10)
                .toUpperCase(Locale.ROOT);
    }
}
