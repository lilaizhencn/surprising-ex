package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.affiliate.service.AffiliateService;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.gateway.provider.telegram.bot.service.TelegramQrCodeService;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import lombok.extern.slf4j.Slf4j;

/** Telegram KOL 看板、层级树、团队成员列表、详情与海报的只读渲染器。 */
@Slf4j
final class TelegramAffiliateViewRenderer {
    private final AffiliateService affiliateService;
    private final TelegramAuthHandler authHandler;
    private final TelegramQrCodeService qrCodeService;
    private final TelegramBotClient botClient;

    TelegramAffiliateViewRenderer(
            AffiliateService affiliateService,
            TelegramAuthHandler authHandler,
            TelegramQrCodeService qrCodeService,
            TelegramBotClient botClient) {
        this.affiliateService = affiliateService;
        this.authHandler = authHandler;
        this.qrCodeService = qrCodeService;
        this.botClient = botClient;
    }

    void renderKolDashboard(
            long chatId,
            Long messageId,
            TelegramUser tgUser,
            String inviteCode,
            String tgDeepLink) {
        long userId = authHandler.resolveUserId(tgUser);
        OverviewSummary s = loadOverview(userId, true);
        String text =
                """
                🤝 <b>KOL / 社区合伙人推广主控台</b>
                %s
                👤 <b>合伙人 UID:</b> <code>%d</code>
                💎 <b>返佣级别:</b> 超级合伙人 (<b>%.1f%%</b> 最高返佣)

                📋 <b>当前生效默认码:</b> <code>%s</code>
                🔗 <b>Telegram 裂变链接 (一键直达):</b>
                <code>%s</code>

                📊 <b>团队与业绩总览:</b>
                • <b>直推好友数:</b> <code>%d 人</code>
                • <b>裂变团队总数:</b> <code>%d 人</code>
                • <b>累计获得佣金:</b> <code>%s USDT</code>
                • <b>待结算佣金:</b> <code>%s USDT</code>
                %s
                💡 <i>提示: 您可在此管理团队层级、查看单个成员业绩，以及调整下级分成比例。</i>
                """
                        .formatted(
                                DIV_LONG,
                                userId,
                                s.ratePpm() / 10000.0,
                                inviteCode,
                                tgDeepLink,
                                s.directCount(),
                                s.teamCount(),
                                s.totalCommission(),
                                s.pendingCommission(),
                                DIV_LONG);
        String shareUrl = shareUrl(tgDeepLink, "🚀 加入 Surprising 顶级交易平台！点击专属通道，享永久交易手续费优惠返现！");
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(url("🚀 一键转发到 TG 群组 / 好友", shareUrl)),
                        row(cb("👥 下级成员与分成管理", "kol:members"), cb("🌳 团队层级架构树", "kol:hierarchy")),
                        row(cb("🖼 生成专属二维码海报", "kol:poster"), cb("➕ 创建分比例邀请码", "kol:create_code")),
                        row(cb("🔄 刷新推广数据", "kol:dashboard"), backMain())));
    }

    void renderHierarchy(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        OverviewSummary s = loadOverview(userId, false);
        long indirectCount = Math.max(0, s.teamCount() - s.directCount());
        String text =
                """
                🌳 <b>合伙人团队层级架构树</b>
                %s
                👑 <b>顶层节点:</b> UID <code>%d</code> (基准返佣 %.1f%%)
                │
                ├── <b>Level 1 (一级直属下线):</b>
                │   • 成员数量: <code>%d 人</code>
                │   • 合作状态: <code>直接裂变 / 可自主设定分成比例</code>
                │
                └── <b>Level 2 (二级间接裂变):</b>
                    • 成员数量: <code>%d 人</code>
                    • 团队网络总计: <code>%d 人</code>
                %s
                💡 <i>提示: 点击【下级成员与分成管理】可对任意直属下级调整收益分成比例。</i>
                """
                        .formatted(
                                DIV_LONG,
                                userId,
                                s.ratePpm() / 10000.0,
                                s.directCount(),
                                indirectCount,
                                s.teamCount(),
                                DIV_LONG);

        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(cb("👥 下级成员与分成管理", "kol:members"), cb("➕ 创建分比例邀请码", "kol:create_code")),
                        row(cb("📊 返回推广看板", "kol:dashboard"), backMain())));
    }

    void renderTeamMembers(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        StringBuilder sb = new StringBuilder("👥 <b>受邀团队成员管理与分成设置</b>\n" + DIV_LONG + "\n");
        List<Map<String, Object>> members = loadMembers(userId);
        TelegramInlineKeyboardMarkup.Builder markup = TelegramInlineKeyboardMarkup.builder();
        if (members.isEmpty()) {
            sb.append("<i>您当前暂无下级受邀成员。</i>\n\n💡 点击下方<b>【生成专属二维码海报】</b>发送到 Telegram 群，立即开启推广！\n");
            markup.addRow(cb("🖼 生成推广海报", "kol:poster"));
        } else {
            sb.append("📊 <b>直属受邀下级成员列表:</b>\n（点击对应按钮可<b>调整分成比例</b>或<b>查看详细战报</b>）：\n\n");
            int i = 1;
            for (Map<String, Object> m : members) {
                long mId = Long.parseLong(m.get("userId").toString());
                String joinDate = extractJoinDate(m);
                double sharePct =
                        (m.get("sharePpm") instanceof Number n ? n.intValue() : 0) / 10000.0;
                String inviteCount = m.getOrDefault("directInviteCount", "0").toString();
                sb.append("<b>#")
                        .append(i++)
                        .append(" UID:</b> <code>")
                        .append(mId)
                        .append("</code>\n")
                        .append("  • 绑定日期: <code>")
                        .append(joinDate)
                        .append("</code>\n")
                        .append("  • 当前分成: <code>")
                        .append(String.format(Locale.ROOT, "%.1f%%", sharePct))
                        .append("</code>");
                if (!"0".equals(inviteCount))
                    sb.append(" | 裂变二级: <code>").append(inviteCount).append("人</code>");
                sb.append("\n\n");
                markup.addRow(
                        cb(
                                "⚙️ 管理 UID "
                                        + mId
                                        + " ("
                                        + String.format(Locale.ROOT, "%.1f%%", sharePct)
                                        + ")",
                                "kol:member:" + mId));
            }
        }
        sb.append(DIV_LONG).append("\n⏱ <i>更新时间: ").append(nowTime()).append("</i>");
        markup.addRow(cb("🌳 查看层级架构", "kol:hierarchy"), cb("➕ 创建分比例邀请码", "kol:create_code"))
                .addRow(cb("📊 返回推广看板", "kol:dashboard"), backMain());
        render(botClient, chatId, messageId, sb.toString(), markup.build());
    }

    void renderMemberDetail(long chatId, Long messageId, TelegramUser tgUser, long memberUserId) {
        long userId = authHandler.resolveUserId(tgUser);
        int currentSharePpm = 100000;
        String joinDate = "近期", inviteCount = "0", contributionStr = "0.00 USDT";
        for (Map<String, Object> m : loadMembers(userId)) {
            if (memberUserId != Long.parseLong(m.get("userId").toString())) continue;
            if (m.get("sharePpm") instanceof Number n) currentSharePpm = n.intValue();
            joinDate = extractJoinDate(m);
            if (m.get("directInviteCount") != null)
                inviteCount = m.get("directInviteCount").toString();
            long sumUnits = sumUnits(m.get("contributions"), "retainedUnits", userId);
            if (sumUnits > 0)
                contributionStr = String.format(Locale.ROOT, "%.2f USDT", sumUnits / 1000000.0);
            break;
        }
        String text =
                """
                👤 <b>下级成员专属管理面板</b>
                %s
                🆔 <b>成员 UID:</b> <code>%d</code>
                🔗 <b>关联关系:</b> 一级直接邀请下级
                📅 <b>绑定时间:</b> <code>%s</code>
                👥 <b>其裂变团队:</b> <code>%s 人</code>
                💰 <b>累计为我贡献返佣:</b> <code>%s</code>
                ⚖️ <b>当前分配给他的佣金分成:</b> <code>%.1f%%</code>

                <i>您可以在下方一键调整分配给该成员的佣金比例（从您的佣金中直接切分给他作为扶持激励）：</i>\
                """
                        .formatted(
                                DIV_LONG,
                                memberUserId,
                                joinDate,
                                inviteCount,
                                contributionStr,
                                currentSharePpm / 10000.0);
        String pfx = "kol:do_share:" + memberUserId + ":";
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb("设为 5%", pfx + "50000"),
                                cb("设为 10%", pfx + "100000"),
                                cb("设为 20%", pfx + "200000")),
                        row(cb("设为 30%", pfx + "300000"), cb("设为 50%", pfx + "500000")),
                        row(cb("✏️ 自定义输入比例", "kol:custom_share:" + memberUserId)),
                        row(cb("👥 返回成员列表", "kol:members"), cb("📊 推广看板", "kol:dashboard"))));
    }

    void renderReferralPoster(
            long chatId, long userId, String inviteCode, String registrationLink, String deepLink) {
        double ratePct = loadOverview(userId, true).ratePpm() / 10000.0;
        String rateLabel =
                String.format(
                        Locale.ROOT, ratePct == Math.floor(ratePct) ? "%.0f" : "%.1f", ratePct);
        String caption =
                """
                🌟 <b>AETERN 专属邀请函海报</b>
                %s
                🔑 <b>专属短邀请码:</b> <code>%s</code>
                💎 <b>最高返佣比例:</b> <code>%s%%</code>
                🌐 <b>专属注册链接:</b> <code>%s</code>
                📲 <b>TG 直达链接:</b> <code>%s</code>

                💡 <i>保存海报并分享给好友，扫码即可直达专属邀请注册页并自动绑定您的短邀请码！</i>\
                """
                        .formatted(DIV_LONG, inviteCode, rateLabel, registrationLink, deepLink);
        String shareText = "🚀 受邀开启 AETERN 机构级数字资产交易体验！点击专属通道，最高享 " + rateLabel + "% 手续费返佣！";
        TelegramInlineKeyboardMarkup markup =
                kb(
                        row(url("🚀 立即转发到 TG", shareUrl(deepLink, shareText))),
                        row(cb("👥 下级成员与分成管理", "kol:members"), cb("📊 推广看板", "kol:dashboard")));
        try {
            byte[] posterBytes =
                    qrCodeService.generateInvitationPosterPng(
                            inviteCode, registrationLink, ratePct, userId);
            botClient.sendPhoto(
                    chatId, posterBytes, "aetern-invite-" + inviteCode + ".png", caption, markup);
        } catch (Exception ex) {
            log.error("Failed to generate KOL invitation poster: {}", ex.getMessage());
            botClient.sendMessage(chatId, caption, markup);
        }
    }

    static String shareUrl(String deepLink, String shareText) {
        return "https://t.me/share/url?url="
                + URLEncoder.encode(deepLink, StandardCharsets.UTF_8)
                + "&text="
                + URLEncoder.encode(shareText, StandardCharsets.UTF_8);
    }

    private OverviewSummary loadOverview(long userId, boolean registerFirst) {
        long direct = 0, team = 0;
        int ratePpm = 300000;
        String paid = "0.00", pending = "0.00";
        if (affiliateService == null)
            return new OverviewSummary(direct, team, ratePpm, paid, pending);
        try {
            if (registerFirst) affiliateService.register(userId, null);
            Map<String, Object> ov = affiliateService.overview(userId, "");
            if (ov != null) {
                if (ov.get("counts") instanceof Map<?, ?> c) {
                    if (c.get("direct") instanceof Number n) direct = n.longValue();
                    if (c.get("team") instanceof Number n) team = n.longValue();
                }
                if (ov.get("rootRatePpm") instanceof Number n) ratePpm = n.intValue();
                long paidUnits = sumUnits(ov.get("balances"), "paidUnits", userId);
                long pendingUnits = sumUnits(ov.get("balances"), "pendingUnits", userId);
                if (paidUnits > 0) paid = String.format(Locale.ROOT, "%.2f", paidUnits / 1000000.0);
                if (pendingUnits > 0)
                    pending = String.format(Locale.ROOT, "%.2f", pendingUnits / 1000000.0);
            }
        } catch (Exception ex) {
            log.debug("Affiliate overview query notice for user {}: {}", userId, ex.getMessage());
        }
        return new OverviewSummary(direct, team, ratePpm, paid, pending);
    }

    private List<Map<String, Object>> loadMembers(long userId) {
        if (affiliateService == null) return List.of();
        try {
            var page = affiliateService.members(userId, userId, 0L);
            return page != null && page.items() != null ? page.items() : List.of();
        } catch (Exception ex) {
            log.debug("Team members query warning for user {}: {}", userId, ex.getMessage());
            return List.of();
        }
    }

    private long sumUnits(Object listObj, String field, long userId) {
        if (!(listObj instanceof List<?> list)) return 0L;
        long sum = 0L;
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) sum += parseUnits(m.get(field), field, userId);
        }
        return sum;
    }

    private long parseUnits(Object raw, String field, long userId) {
        if (raw == null) return 0L;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(raw.toString().trim());
        } catch (NumberFormatException ex) {
            log.warn(
                    "Invalid affiliate {} value '{}' for user {}: {}",
                    field,
                    raw,
                    userId,
                    ex.getMessage());
            return 0L;
        }
    }

    private static String extractJoinDate(Map<String, Object> m) {
        String raw = m.getOrDefault("acceptedAt", m.getOrDefault("createdAt", "近期")).toString();
        return raw.length() > 10 ? raw.substring(0, 10) : raw;
    }

    private record OverviewSummary(
            long directCount,
            long teamCount,
            int ratePpm,
            String totalCommission,
            String pendingCommission) {}
}
