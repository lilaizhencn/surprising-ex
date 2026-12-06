package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.service.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.service.OrderService;
import java.math.BigDecimal;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramTradeHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramTradeHandler.class);
    private static final List<ProductLine> TRADE_LINES =
            List.of(ProductLine.LINEAR_PERPETUAL, ProductLine.SPOT);
    private final GatewayProductServices products;
    private final TelegramAuthHandler authHandler;
    private final TelegramSessionService sessionService;
    private final TelegramBotSecurityService securityService;
    private final TelegramBotClient botClient;
    private final TelegramBotProperties properties;
    private final TelegramI18nService i18n;

    public TelegramTradeHandler(
            GatewayProductServices products,
            TelegramAuthHandler authHandler,
            TelegramSessionService sessionService,
            TelegramBotSecurityService securityService,
            TelegramBotClient botClient,
            TelegramBotProperties properties,
            TelegramI18nService i18n) {
        this.products = products;
        this.authHandler = authHandler;
        this.sessionService = sessionService;
        this.securityService = securityService;
        this.botClient = botClient;
        this.properties = properties;
        this.i18n = i18n;
    }

    public void renderTradeCenter(long chatId, Long messageId, TelegramUser tgUser) {
        sessionService.clearState(tgUser.id());
        Locale loc = locale(i18n, tgUser);
        String text =
                t(i18n, "trade.title", loc, "⚡ <b>Surprising 交易中心</b>")
                        + "\n"
                        + DIV
                        + "\n"
                        + t(i18n, "trade.choose_action", loc, "请选择交易方式：");
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                webApp(
                                        t(i18n, "menu.open_miniapp_btn", loc, "🚀 打开 Mini App"),
                                        properties.getWebappUrl())),
                        row(
                                cb("🟢 Buy BTC", "trade:fast:BTC-USDT:BUY"),
                                cb("🔴 Sell BTC", "trade:fast:BTC-USDT:SELL")),
                        row(
                                cb("🟢 Buy ETH", "trade:fast:ETH-USDT:BUY"),
                                cb("🔴 Sell ETH", "trade:fast:ETH-USDT:SELL")),
                        row(
                                cb(t(i18n, "menu.btn.positions", loc, "📈 持仓"), "menu:positions"),
                                cb(t(i18n, "menu.btn.back", loc, "⬅️ 返回"), "menu:main"))));
    }

    public void startFastTradeQtyStep(
            long chatId, Long messageId, TelegramUser tgUser, String symbol, String side) {
        startStep(
                sessionService,
                tgUser.id(),
                TelegramSessionState.Step.TRADE_AWAITING_QUANTITY,
                Map.of("symbol", symbol, "side", side),
                5);
        String text =
                """
                🔢 <b>输入下单委托数量</b>
                %s
                标的合约: <b>%s</b>
                下单方向: <b>%s</b>
                订单类型: <b>市价委托 (Market Order)</b>

                请在下方聊天输入框直接回复您要开仓的<b>数量</b>（例如: <code>0.01</code> 或 <code>0.5</code>）：\
                """
                        .formatted(DIV, symbol, sideLabel(side));
        render(botClient, chatId, messageId, text, singleRowKb(cb("❌ 取消下单", "menu:trade")));
    }

    public void handleQuantityInput(
            long chatId, TelegramUser tgUser, String qtyText, TelegramSessionState state) {
        BigDecimal qty =
                parsePositive(
                        botClient,
                        chatId,
                        qtyText,
                        "❌ 下单数量必须大于 0，请重新输入：",
                        "❌ 数量格式有误，请输入有效数字（例如 0.05）：");
        if (qty == null) return;
        state.putData("quantity", qty.toPlainString());
        long userId = authHandler.resolveUserId(tgUser);
        String symbol = (String) state.getData().get("symbol"),
                side = (String) state.getData().get("side");
        StringBuilder sb =
                new StringBuilder(
                        """
                        📋 <b>请确认快捷市价委托订单</b>
                        %s
                        🪙 <b>标的合约:</b> <code>%s</code>
                        🧭 <b>下单方向:</b> <b>%s</b>
                        📦 <b>委托数量:</b> <code>%s</code>
                        ⚡ <b>类型:</b> 市价即时成交 (IOC)

                        """
                                .formatted(DIV, symbol, sideLabel(side), qty.toPlainString()));
        sendSecurityConfirm(
                botClient,
                sessionService,
                chatId,
                tgUser.id(),
                securityService.getSettings(userId).securityMode(),
                state,
                sb,
                "✅ 确认市价下单",
                "trade:confirm_execute",
                "❌ 取消下单",
                "❌ 取消",
                "menu:trade",
                TelegramSessionState.Step.TRADE_AWAITING_CREDENTIAL,
                "下单");
    }

    public void handleCredentialInput(
            long chatId, TelegramUser tgUser, String credential, TelegramSessionState state) {
        if (!securityService.verifyActionSecurity(
                authHandler.resolveUserId(tgUser), "TRADE", credential.trim())) {
            botClient.sendMessage(chatId, "❌ 安全凭证验证失败（密码或验证码错误），请重新输入：", null);
            return;
        }
        executeTrade(chatId, null, tgUser, state);
    }

    public void executeTrade(
            long chatId, Long messageId, TelegramUser tgUser, TelegramSessionState state) {
        long userId = authHandler.resolveUserId(tgUser);
        String symbol = (String) state.getData().get("symbol"),
                sideStr = (String) state.getData().get("side");
        BigDecimal qty = new BigDecimal((String) state.getData().get("quantity"));
        OrderSide side = OrderSide.valueOf(sideStr);
        String clientOrderId = "tg_ord_" + UUID.randomUUID().toString().substring(0, 12);
        PlaceOrderRequest req =
                new PlaceOrderRequest(
                        userId,
                        clientOrderId,
                        symbol,
                        side,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        0L,
                        qty.movePointRight(4).longValue(),
                        MarginMode.CROSS,
                        PositionSide.NET,
                        false,
                        false);
        boolean placed = false;
        String errorMsg = null;
        for (ProductLine line : enabledLines(products, TRADE_LINES)) {
            try {
                OrderResponse res = products.service(line, OrderService.class).place(req);
                if (res != null && res.status() != OrderStatus.REJECTED) {
                    placed = true;
                    break;
                }
                if (res != null && res.rejectReason() != null) errorMsg = res.rejectReason();
            } catch (Exception ex) {
                errorMsg = ex.getMessage();
                log.warn("Place order failed on line {}: {}", line, errorMsg);
            }
        }
        sessionService.clearState(tgUser.id());
        if (placed) {
            String text =
                    """
                    🎉 <b>市价下单成功已提交！</b>
                    %s
                    🪙 <b>标的合约:</b> <code>%s</code>
                    🧭 <b>下单方向:</b> %s
                    📦 <b>委托数量:</b> <code>%s</code>
                    🆔 <b>客户端单号:</b> <code>%s</code>
                    ⚡ <b>状态:</b> 🟢 撮合核心已受理\
                    """
                            .formatted(
                                    DIV,
                                    symbol,
                                    side == OrderSide.BUY ? "🟢 买入/做多" : "🔴 卖出/做空",
                                    qty.toPlainString(),
                                    clientOrderId);
            render(
                    botClient,
                    chatId,
                    messageId,
                    text,
                    kb(
                            row(cb("📈 查看我的持仓", "menu:positions"), cb("⚡ 继续快捷交易", "menu:trade")),
                            row(backMain())));
        } else {
            String text =
                    "❌ <b>下单未成功:</b> " + errMsg(errorMsg, "保证金不足或核心服务暂不可用") + "\n\n请检查账户保证金余额后重试。";
            render(
                    botClient,
                    chatId,
                    messageId,
                    text,
                    kb(row(cb("🔄 重新下单", "menu:trade")), row(backMain())));
        }
    }

    private static String sideLabel(String side) {
        return "BUY".equalsIgnoreCase(side) ? "🟢 买入 / 做多" : "🔴 卖出 / 做空";
    }
}
