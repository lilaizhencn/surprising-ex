package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.provider.service.AccountService;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.service.OrderService;
import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramPositionHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramPositionHandler.class);
    private final GatewayProductServices products;
    private final TelegramAuthHandler authHandler;
    private final TelegramBotClient botClient;

    public TelegramPositionHandler(
            GatewayProductServices products,
            TelegramAuthHandler authHandler,
            TelegramBotClient botClient) {
        this.products = products;
        this.authHandler = authHandler;
        this.botClient = botClient;
    }

    public void renderPositions(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        List<PositionResponse> active = new ArrayList<>();
        for (ProductLine line : enabledLines(products, PERP_LINES))
            active.addAll(loadActivePositions(userId, line));
        StringBuilder sb = new StringBuilder("📈 <b>合约持仓与盈亏看板</b>\n" + DIV_LONG + "\n");
        var markup = TelegramInlineKeyboardMarkup.builder();
        if (active.isEmpty()) {
            sb.append("<i>您当前暂无未平仓合约持仓。</i>\n\n💡 您可以随时进行快捷开仓，或在 Mini App 中体验全功能交易！\n");
            markup.addRow(
                            cb("⚡ 快捷开多 BTC", "trade:fast:BTC-USDT:BUY"),
                            cb("🔴 快捷做空 BTC", "trade:fast:BTC-USDT:SELL"))
                    .addRow(cb("🔄 刷新持仓", "menu:positions"));
        } else {
            sb.append("📊 活跃合约持仓共 <b>").append(active.size()).append("</b> 笔：\n\n");
            DecimalFormat pf = new DecimalFormat("#,##0.00"), qf = new DecimalFormat("#,##0.0000");
            int idx = 1;
            for (PositionResponse p : active) {
                BigDecimal qty =
                        BigDecimal.valueOf(Math.abs(p.signedQuantitySteps())).movePointLeft(4);
                BigDecimal entry = BigDecimal.valueOf(p.entryPriceTicks()).movePointLeft(2);
                sb.append("<b>#")
                        .append(idx++)
                        .append(" ")
                        .append(p.instrumentId())
                        .append("</b> (")
                        .append(p.signedQuantitySteps() > 0 ? "🟢 做多 (LONG)" : "🔴 做空 (SHORT)")
                        .append(")\n")
                        .append("• 模式: <code>")
                        .append(p.marginMode())
                        .append("</code>\n")
                        .append("• 持仓数量: <code>")
                        .append(qf.format(qty))
                        .append("</code>\n")
                        .append("• 开仓均价: <code>$")
                        .append(pf.format(entry))
                        .append("</code>\n")
                        .append("• 开仓名义价值: <code>$")
                        .append(pf.format(qty.multiply(entry)))
                        .append("</code>\n")
                        .append("────────────────────────────\n");
                String key = p.instrumentId() + ":" + p.marginMode();
                markup.addRow(
                        cb("⚡ 市价全平 100%", "pos:confirm_close:" + key + ":100"),
                        cb("⚖️ 平半仓 50%", "pos:confirm_close:" + key + ":50"));
            }
            markup.addRow(cb("🔄 刷新持仓", "menu:positions"), cb("⚡ 快捷交易", "menu:trade"));
        }
        sb.append("⏱ <i>更新时间: ").append(nowTime()).append(" (UTC+8)</i>");
        markup.addRow(backMain());
        render(botClient, chatId, messageId, sb.toString(), markup.build());
    }

    public void renderConfirmClose(
            long chatId,
            long messageId,
            TelegramUser tgUser,
            String instrumentId,
            String marginModeStr,
            String percent) {
        String pct = (Guards.hasText(percent)) ? percent : "100";
        String actionName = "100".equals(pct) ? "市价全平 (100%)" : "平半仓 (" + pct + "%)";
        String text =
                """
                ⚠️ <b>请确认是否市价平仓？</b>
                %s
                🪙 <b>标的合约:</b> <code>%s</code>
                🛡 <b>保证金模式:</b> <code>%s</code>
                ⚡ <b>操作类型:</b> <b>%s</b>

                <i>点击确认后，系统将立即以撮合市价撮合成交，请核对后确认。</i>\
                """
                        .formatted(DIV_LONG, instrumentId, marginModeStr, actionName);
        botClient.editMessageText(
                chatId,
                messageId,
                text,
                singleRowKb(
                        cb(
                                "✅ 确认平仓",
                                "pos:do_close:" + instrumentId + ":" + marginModeStr + ":" + pct),
                        cb("❌ 取消返回", "menu:positions")));
    }

    public void executeClosePosition(
            long chatId,
            long messageId,
            TelegramUser tgUser,
            String instrumentId,
            String marginModeStr,
            String percent) {
        long userId = authHandler.resolveUserId(tgUser);
        String clientOrderId = "tg_close_" + UUID.randomUUID().toString().substring(0, 12);
        var req =
                new ClosePositionRequest(
                        userId,
                        clientOrderId,
                        instrumentId,
                        MarginMode.valueOf(marginModeStr),
                        PositionSide.NET);
        boolean closed = false;
        String errorMsg = null;
        for (ProductLine line : enabledLines(products, PERP_LINES)) {
            try {
                if (products.service(line, OrderService.class).closePosition(req) != null) {
                    closed = true;
                    break;
                }
            } catch (Exception ex) {
                errorMsg = ex.getMessage();
                log.warn("Close position attempt failed on line {}: {}", line, errorMsg);
            }
        }
        if (closed) {
            String text =
                    """
                    🎉 <b>平仓委托已成功提交！</b>
                    %s
                    🪙 <b>标的合约:</b> <code>%s</code>
                    ⚡ <b>委托类型:</b> %s
                    🆔 <b>委托编号:</b> <code>%s</code>
                    状态: 🟢 撮合核心已受理成交\
                    """
                            .formatted(
                                    DIV_LONG,
                                    instrumentId,
                                    "50".equals(percent) ? "平半仓 (50%)" : "市价全平 (100%)",
                                    clientOrderId);
            botClient.editMessageText(
                    chatId,
                    messageId,
                    text,
                    kb(row(cb("📈 查看最新持仓", "menu:positions")), row(backMain())));
        } else {
            botClient.editMessageText(
                    chatId,
                    messageId,
                    "❌ <b>平仓未完成:</b> "
                            + errMsg(errorMsg, "未找到对应活跃仓位或交易核心暂不可用。")
                            + "\n\n请核对仓位状态后重试。",
                    kb(row(cb("📈 返回持仓", "menu:positions")), row(backMain())));
        }
    }

    private List<PositionResponse> loadActivePositions(long userId, ProductLine line) {
        try {
            PositionQueryResponse res =
                    products.service(line, AccountService.class).positions(userId);
            return res == null || res.positions() == null
                    ? List.of()
                    : res.positions().stream().filter(p -> p.signedQuantitySteps() != 0).toList();
        } catch (Exception ex) {
            log.warn(
                    "Failed to query positions for userId={} line={}: {}",
                    userId,
                    line,
                    ex.getMessage());
            return List.of();
        }
    }
}
