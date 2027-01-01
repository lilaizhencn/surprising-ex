package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.telegram.bot.broadcast.TelegramBroadcastRepository;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.handler.*;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.*;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class TelegramUpdateDispatcher {
    private static final Set<String> QUICK_SYMBOLS = Set.of("btc", "eth", "sol", "doge", "xrp");

    @FunctionalInterface
    private interface CbAction {
        void run(long chatId, long msgId, TelegramUser user);
    }

    @FunctionalInterface
    private interface PrefixAction {
        void run(long chatId, long msgId, TelegramUser user, String data, String[] parts);
    }

    @FunctionalInterface
    private interface TextAction {
        void run(long chatId, TelegramUser user, String text);
    }

    private record PrefixRoute(String prefix, PrefixAction action) {}

    private record TextRoute(List<String> prefixes, Set<String> aliases, TextAction action) {
        boolean matches(String text) {
            for (String p : prefixes) if (text.startsWith(p)) return true;
            for (String a : aliases) if (a.equalsIgnoreCase(text)) return true;
            return false;
        }
    }

    private final TelegramBotClient botClient;
    private final TelegramSessionService sessionService;
    private final TelegramAuthHandler authHandler;
    private final TelegramWithdrawHandler withdrawHandler;
    private final TelegramTradeHandler tradeHandler;
    private final TelegramTransferHandler transferHandler;
    private final TelegramSettingsHandler settingsHandler;
    private final TelegramAffiliateHandler affiliateHandler;
    private final TelegramMarketHandler marketHandler;
    private final TelegramBroadcastRepository chats;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.surprising.gateway.provider.social.SocialBindingService socialBindingService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.surprising.gateway.provider.social.UserIntegrationsService userIntegrationsService;
    private final Map<String, CbAction> exactCallbacks;
    private final List<PrefixRoute> prefixCallbacks;
    private final List<TextRoute> textRoutes;

    public TelegramUpdateDispatcher(
            TelegramBotClient botClient,
            TelegramSessionService sessionService,
            TelegramAuthHandler authHandler,
            TelegramAssetHandler assetHandler,
            TelegramMarketHandler marketHandler,
            TelegramPositionHandler positionHandler,
            TelegramOrderHandler orderHandler,
            TelegramTradeHandler tradeHandler,
            TelegramDepositHandler depositHandler,
            TelegramWithdrawHandler withdrawHandler,
            TelegramTransferHandler transferHandler,
            TelegramSettingsHandler settingsHandler,
            TelegramAffiliateHandler affiliateHandler,
            TelegramBroadcastRepository chats) {
        this.botClient = botClient;
        this.sessionService = sessionService;
        this.authHandler = authHandler;
        this.withdrawHandler = withdrawHandler;
        this.tradeHandler = tradeHandler;
        this.transferHandler = transferHandler;
        this.settingsHandler = settingsHandler;
        this.affiliateHandler = affiliateHandler;
        this.marketHandler = marketHandler;
        this.chats = chats;
        this.exactCallbacks =
                Map.ofEntries(
                        Map.entry("menu:main", authHandler::renderMainMenu),
                        Map.entry("menu:assets", assetHandler::renderAssets),
                        Map.entry(
                                "menu:market",
                                (c, m, u) -> marketHandler.renderMarketOverview(c, m, "BTC-USDT")),
                        Map.entry("menu:positions", positionHandler::renderPositions),
                        Map.entry("menu:orders", orderHandler::renderOpenOrders),
                        Map.entry("menu:trade", tradeHandler::renderTradeCenter),
                        Map.entry("menu:deposit", depositHandler::renderChainSelection),
                        Map.entry("menu:withdraw", withdrawHandler::renderChainSelection),
                        Map.entry("menu:transfer", transferHandler::renderDirectionSelection),
                        Map.entry("menu:settings", settingsHandler::renderSettings),
                        Map.entry("kol:dashboard", affiliateHandler::renderKolDashboard),
                        Map.entry(
                                "kol:poster",
                                (c, m, u) -> affiliateHandler.renderReferralPoster(c, u)),
                        Map.entry("kol:members", affiliateHandler::renderTeamMembers),
                        Map.entry("kol:hierarchy", affiliateHandler::renderHierarchy),
                        Map.entry(
                                "kol:create_code", affiliateHandler::renderCreateCustomInvitation),
                        Map.entry("orders:cancel_all", orderHandler::executeCancelAll),
                        Map.entry(
                                "trade:confirm_execute",
                                (c, m, u) ->
                                        sessionService
                                                .getState(u.id())
                                                .ifPresent(s ->
                                                        tradeHandler.executeTrade(c, m, u, s))),
                        Map.entry(
                                "withdraw:confirm_execute",
                                (c, m, u) ->
                                        sessionService
                                                .getState(u.id())
                                                .ifPresent(s ->
                                                        withdrawHandler.executeWithdrawal(
                                                                c, m, u, s))),
                        Map.entry("settings:begin_pin", settingsHandler::startPinSetupStep),
                        Map.entry("settings:lang:menu", settingsHandler::renderLanguageSettings));
        this.prefixCallbacks =
                List.of(
                        new PrefixRoute(
                                "kol:do_create_code:",
                                (c, m, u, d, p) ->
                                        affiliateHandler.executeCreateCustomInvitation(
                                                c, m, u, Integer.parseInt(p[2]))),
                        new PrefixRoute(
                                "kol:member:",
                                (c, m, u, d, p) ->
                                        affiliateHandler.renderMemberDetail(
                                                c, m, u, Long.parseLong(p[2]))),
                        new PrefixRoute(
                                "kol:do_share:",
                                (c, m, u, d, p) ->
                                        affiliateHandler.executeSetShare(
                                                c,
                                                m,
                                                u,
                                                Long.parseLong(p[2]),
                                                Integer.parseInt(p[3]))),
                        new PrefixRoute(
                                "kol:custom_share:",
                                (c, m, u, d, p) ->
                                        affiliateHandler.startCustomShareInput(
                                                c, m, u, Long.parseLong(p[2]))),
                        new PrefixRoute(
                                "market:depth:",
                                (c, m, u, d, p) ->
                                        marketHandler.renderOrderBookDepth(c, m, d.substring(13))),
                        new PrefixRoute(
                                "market:view:",
                                (c, m, u, d, p) ->
                                        marketHandler.renderMarketOverview(c, m, d.substring(12))),
                        new PrefixRoute(
                                "orders:cancel:",
                                (c, m, u, d, p) ->
                                        orderHandler.executeCancelOrder(
                                                c, m, u, Long.parseLong(p[2]), p[3])),
                        new PrefixRoute(
                                "trade:symbol:",
                                (c, m, u, d, p) ->
                                        tradeHandler.startFastTradeQtyStep(
                                                c, m, u, d.substring(13), "BUY")),
                        new PrefixRoute(
                                "trade:fast:",
                                (c, m, u, d, p) ->
                                        tradeHandler.startFastTradeQtyStep(c, m, u, p[2], p[3])),
                        new PrefixRoute(
                                "pos:confirm_close:",
                                (c, m, u, d, p) ->
                                        positionHandler.renderConfirmClose(
                                                c, m, u, p[2], p[3], p.length > 4 ? p[4] : "100")),
                        new PrefixRoute(
                                "pos:do_close:",
                                (c, m, u, d, p) ->
                                        positionHandler.executeClosePosition(
                                                c, m, u, p[2], p[3], p.length > 4 ? p[4] : "100")),
                        new PrefixRoute(
                                "deposit:get:",
                                (c, m, u, d, p) ->
                                        depositHandler.handleGetAddress(c, m, u, d.substring(12))),
                        new PrefixRoute(
                                "withdraw:step1:",
                                (c, m, u, d, p) ->
                                        withdrawHandler.startWithdrawAddressStep(
                                                c, m, u, p[2], p[3])),
                        new PrefixRoute(
                                "transfer:dir:",
                                (c, m, u, d, p) ->
                                        transferHandler.startTransferAmountStep(
                                                c, m, u, p[2], p[3], p[4])),
                        new PrefixRoute(
                                "settings:mode:",
                                (c, m, u, d, p) ->
                                        settingsHandler.handleModeChange(c, m, u, d.substring(14))),
                        new PrefixRoute(
                                "approval:approve:",
                                (c, m, u, d, p) ->
                                        handleApprovalCallback(c, m, u, d.substring(17), true)),
                        new PrefixRoute(
                                "approval:reject:",
                                (c, m, u, d, p) ->
                                        handleApprovalCallback(c, m, u, d.substring(16), false)),
                        new PrefixRoute(
                                "settings:lang:set:",
                                (c, m, u, d, p) ->
                                        settingsHandler.handleLanguageChange(
                                                c, m, u, d.substring(18))));
        this.textRoutes =
                List.of(
                        new TextRoute(
                                List.of("/start bind_"),
                                Set.of(),
                                (c, u, t) -> handleSocialBindDeepLink(c, u, t.substring(12).trim())),
                        new TextRoute(
                                List.of("/start aff_"),
                                Set.of(),
                                (c, u, t) ->
                                        affiliateHandler.handleDeepLinkInvitation(
                                                c, u, t.substring(11).trim())),
                        new TextRoute(
                                List.of("/start", "/menu"),
                                Set.of("主菜单", "Menu", "Main Menu", "Главное меню"),
                                (c, u, t) -> authHandler.sendWelcomeAndMainMenu(c, u)),
                        new TextRoute(
                                List.of("/assets"),
                                Set.of("💰 账户资产", "💰 Assets", "💰 Активы", "资产", "Assets"),
                                (c, u, t) -> assetHandler.renderAssets(c, null, u)),
                        new TextRoute(
                                List.of("/depth"),
                                Set.of(),
                                (c, u, t) ->
                                        marketHandler.renderOrderBookDepth(
                                                c, null, secondToken(t))),
                        new TextRoute(
                                List.of("/price", "/market"),
                                Set.of("📊 实时行情", "📊 Market", "📊 Рынок", "行情", "Market"),
                                (c, u, t) ->
                                        marketHandler.renderMarketOverview(
                                                c, null, secondToken(t))),
                        new TextRoute(
                                List.of("/positions"),
                                Set.of("📈 合约持仓", "📈 Positions", "📈 Позиции", "持仓", "Positions"),
                                (c, u, t) -> positionHandler.renderPositions(c, null, u)),
                        new TextRoute(
                                List.of("/orders"),
                                Set.of("📋 当前挂单", "📋 Open Orders", "📋 Ордера", "挂单", "Orders"),
                                (c, u, t) -> orderHandler.renderOpenOrders(c, null, u)),
                        new TextRoute(
                                List.of("/trade"),
                                Set.of(
                                        "⚡ 快捷交易",
                                        "⚡ Fast Trade",
                                        "⚡ Быстрая торговля",
                                        "交易",
                                        "Trade"),
                                (c, u, t) -> tradeHandler.renderTradeCenter(c, null, u)),
                        new TextRoute(
                                List.of("/deposit"),
                                Set.of("💳 充值", "💳 Deposit", "💳 Депозит", "充币", "Deposit"),
                                (c, u, t) -> depositHandler.renderChainSelection(c, null, u)),
                        new TextRoute(
                                List.of("/withdraw"),
                                Set.of("💸 提币", "💸 Withdraw", "💸 Вывод", "提现", "Withdraw"),
                                (c, u, t) -> withdrawHandler.renderChainSelection(c, null, u)),
                        new TextRoute(
                                List.of("/transfer"),
                                Set.of("🔄 划转", "🔄 Transfer", "🔄 Перевод", "资金划转", "Transfer"),
                                (c, u, t) -> transferHandler.renderDirectionSelection(c, null, u)),
                        new TextRoute(
                                List.of("/kol", "/affiliate"),
                                Set.of(
                                        "🤝 邀请返佣",
                                        "🤝 Referral (KOL)",
                                        "🤝 Рефералы (KOL)",
                                        "邀请",
                                        "Referral"),
                                (c, u, t) -> affiliateHandler.renderKolDashboard(c, null, u)),
                        new TextRoute(
                                List.of("/settings"),
                                Set.of("⚙️ 设置", "⚙️ Settings", "⚙️ Настройки", "安全设置", "Settings"),
                                (c, u, t) -> settingsHandler.renderSettings(c, null, u)));
    }

    public void dispatch(TelegramUpdate update) {
        if (update == null) return;
        try {
            if (update.callbackQuery() != null) handleCallbackQuery(update.callbackQuery());
            else if (update.message() != null) handleMessage(update.message());
        } catch (Exception ex) {
            log.error(
                    "Error dispatching Telegram update id={}: {}",
                    update.updateId(),
                    ex.getMessage(),
                    ex);
            Long chatId = update.getChatId();
            if (chatId != null) botClient.sendMessage(chatId, "⚠️ 处理请求时发生异常，请稍后重试或联系客服。", null);
        }
    }

    private void handleCallbackQuery(TelegramCallbackQuery cq) {
        String data = cq.data();
        if (data == null) return;
        botClient.answerCallbackQuery(cq.id(), null, false);
        long chatId = cq.message().chat().id(), msgId = cq.message().messageId();
        TelegramUser tgUser = cq.from();
        authHandler.resolveUserId(tgUser);
        rememberChat(tgUser, chatId);
        log.info("Telegram callback data: {} from userId={}", data, tgUser.id());
        CbAction exact = exactCallbacks.get(data);
        if (exact != null) {
            exact.run(chatId, msgId, tgUser);
            return;
        }
        String[] parts = data.split(":");
        for (PrefixRoute route : prefixCallbacks) {
            if (data.startsWith(route.prefix())) {
                route.action().run(chatId, msgId, tgUser, data, parts);
                return;
            }
        }
    }

    private void handleMessage(TelegramMessage msg) {
        String text = msg.text();
        if (text == null || msg.from() == null || msg.chat() == null) return;
        text = text.trim();
        long chatId = msg.chat().id();
        TelegramUser tgUser = msg.from();
        if (text.startsWith("/start")) authHandler.registerUser(tgUser);
        else authHandler.resolveUserId(tgUser);
        rememberChat(tgUser, chatId);
        if (handleSessionInput(chatId, tgUser, text)) return;
        if (QUICK_SYMBOLS.contains(text.toLowerCase())) {
            marketHandler.renderMarketOverview(chatId, null, text.toUpperCase() + "-USDT");
            return;
        }
        for (TextRoute route : textRoutes) {
            if (route.matches(text)) {
                route.action().run(chatId, tgUser, text);
                return;
            }
        }
        authHandler.sendWelcomeAndMainMenu(chatId, tgUser);
    }

    private boolean handleSessionInput(long chatId, TelegramUser tgUser, String text) {
        var opt = sessionService.getState(tgUser.id());
        if (opt.isEmpty()) return false;
        TelegramSessionState state = opt.get();
        switch (state.getStep()) {
            case WITHDRAW_AWAITING_ADDRESS ->
                    withdrawHandler.handleAddressInput(chatId, tgUser, text, state);
            case WITHDRAW_AWAITING_AMOUNT ->
                    withdrawHandler.handleAmountInput(chatId, tgUser, text, state);
            case WITHDRAW_AWAITING_CREDENTIAL ->
                    withdrawHandler.handleCredentialInput(chatId, tgUser, text, state);
            case TRADE_AWAITING_QUANTITY ->
                    tradeHandler.handleQuantityInput(chatId, tgUser, text, state);
            case TRADE_AWAITING_CREDENTIAL ->
                    tradeHandler.handleCredentialInput(chatId, tgUser, text, state);
            case TRANSFER_AWAITING_AMOUNT ->
                    transferHandler.handleAmountInput(chatId, tgUser, text, state);
            case SETTINGS_AWAITING_NEW_PIN -> settingsHandler.handlePinInput(chatId, tgUser, text);
            case KOL_AWAITING_CUSTOM_SHARE ->
                    affiliateHandler.handleCustomShareInput(chatId, tgUser, text, state);
            default -> {
                return false;
            }
        }
        return true;
    }

    private void rememberChat(TelegramUser user, long chatId) {
        if (user == null || chats == null) return;
        try {
            chats.rememberChat(String.valueOf(user.id()), chatId);
        } catch (RuntimeException ex) {
            log.warn(
                    "Failed to remember Telegram chat for subject {}: {}",
                    user.id(),
                    ex.getMessage());
        }
    }

    private void handleApprovalCallback(
            long chatId, long msgId, TelegramUser tgUser, String approvalId, boolean approve) {
        if (userIntegrationsService == null || tgUser == null) {
            botClient.editMessageText(chatId, msgId, "⚠️ 审批服务暂不可用。", null);
            return;
        }
        String result =
                userIntegrationsService.handleTelegramApprovalCallback(
                        tgUser.id(), approvalId, approve);
        botClient.editMessageText(chatId, msgId, result, null);
    }

    private void handleSocialBindDeepLink(long chatId, TelegramUser tgUser, String token) {
        if (socialBindingService == null || tgUser == null) {
            botClient.sendMessage(chatId, "⚠️ 绑定服务暂不可用，请稍后重试。", null);
            return;
        }
        String displayName =
                ((tgUser.firstName() == null ? "" : tgUser.firstName())
                                + " "
                                + (tgUser.lastName() == null ? "" : tgUser.lastName()))
                        .trim();
        try {
            var boundUser =
                    socialBindingService.completeTelegramDeepLinkBind(
                            token,
                            chatId,
                            tgUser.id(),
                            tgUser.username(),
                            displayName.isEmpty() ? tgUser.username() : displayName);
            if (boundUser.isPresent()) {
                botClient.sendMessage(
                        chatId,
                        "✅ <b>Telegram 账号绑定成功！</b>\n\n"
                                + "已自动为您开启 Telegram 实时通知，您可返回网页端「用户中心」管理具体通知类型（安全告警、资产变动、风控强平、成交、C2C 等）。",
                        null);
            } else {
                botClient.sendMessage(
                        chatId, "⚠️ 绑定链接已过期或无效，请返回网页端「用户中心」重新点击绑定。", null);
            }
        } catch (IllegalStateException conflict) {
            botClient.sendMessage(chatId, "❌ " + conflict.getMessage(), null);
        } catch (Exception ex) {
            log.warn("Telegram deep-link bind failed chatId={}: {}", chatId, ex.getMessage());
            botClient.sendMessage(chatId, "⚠️ 绑定未完成，请稍后重试。", null);
        }
    }

    private static String secondToken(String text) {
        String[] parts = text.split("\\s+");
        return parts.length > 1 ? parts[1] : "BTC-USDT";
    }
}
