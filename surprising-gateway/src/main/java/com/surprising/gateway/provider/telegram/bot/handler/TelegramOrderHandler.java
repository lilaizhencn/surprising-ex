package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.OrderResponse;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.model.OrderDomainModels.ActiveOrderPageQuery;
import com.surprising.trading.order.service.OrderService;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramOrderHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramOrderHandler.class);
    private final GatewayProductServices products;
    private final TelegramAuthHandler authHandler;
    private final TelegramBotClient botClient;

    public TelegramOrderHandler(
            GatewayProductServices products,
            TelegramAuthHandler authHandler,
            TelegramBotClient botClient) {
        this.products = products;
        this.authHandler = authHandler;
        this.botClient = botClient;
    }

    public void renderOpenOrders(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        List<OrderResponse> openOrders = new ArrayList<>();
        for (ProductLine line : enabledLines(products, ALL_LINES)) {
            try {
                var resp =
                        products.service(line, OrderService.class)
                                .openOrders(userId, null, new ActiveOrderPageQuery(50, 0L), null);
                if (resp != null && resp.orders() != null) openOrders.addAll(resp.orders());
            } catch (Exception ex) {
                log.debug(
                        "No open orders found for user {} on line {}: {}",
                        userId,
                        line,
                        ex.getMessage());
            }
        }
        StringBuilder sb = new StringBuilder("📋 <b>当前活跃委托挂单列表</b>\n" + DIV + "\n");
        var markup = TelegramInlineKeyboardMarkup.builder();
        if (openOrders.isEmpty()) {
            sb.append("<i>您当前没有未成交的挂单委托。</i>\n\n💡 您可以进行快捷下单或在 Mini App 中挂单交易。");
            markup.addRow(cb("⚡ 快捷下单", "menu:trade"), cb("🔄 刷新挂单", "menu:orders"));
        } else {
            sb.append("📊 当前活跃委托共 <b>").append(openOrders.size()).append("</b> 笔：\n\n");
            int idx = 1;
            for (OrderResponse o : openOrders) {
                BigDecimal price = BigDecimal.valueOf(o.priceTicks()).movePointLeft(2);
                BigDecimal qty = BigDecimal.valueOf(o.quantitySteps()).movePointLeft(4);
                BigDecimal executed =
                        BigDecimal.valueOf(o.executedQuantitySteps()).movePointLeft(4);
                sb.append("<b>#")
                        .append(idx++)
                        .append(" ")
                        .append(o.instrumentId())
                        .append("</b>\n")
                        .append("  • 方向: ")
                        .append("BUY".equalsIgnoreCase(o.side().name()) ? "🟢 买入" : "🔴 卖出")
                        .append(" | 单号: <code>")
                        .append(o.orderId())
                        .append("</code>\n")
                        .append("  • 委托价: <code>$")
                        .append(price.stripTrailingZeros().toPlainString())
                        .append("</code>\n")
                        .append("  • 数量: <code>")
                        .append(qty.stripTrailingZeros().toPlainString())
                        .append("</code>");
                if (executed.compareTo(BigDecimal.ZERO) > 0) {
                    sb.append(" (已成交: <code>")
                            .append(executed.stripTrailingZeros().toPlainString())
                            .append("</code>)");
                }
                sb.append("\n\n");
                markup.addRow(
                        cb(
                                "❌ 撤单 #" + o.orderId(),
                                "orders:cancel:" + o.orderId() + ":" + o.instrumentId()));
            }
            markup.addRow(cb("⚠️ 一键全部撤单", "orders:cancel_all"), cb("🔄 刷新列表", "menu:orders"));
        }
        markup.addRow(backMain());
        render(botClient, chatId, messageId, sb.toString(), markup.build());
    }

    public void executeCancelOrder(
            long chatId, long messageId, TelegramUser tgUser, long orderId, String instrumentId) {
        CancelOrderRequest req = new CancelOrderRequest(authHandler.resolveUserId(tgUser), orderId);
        boolean cancelled = false;
        for (ProductLine line : enabledLines(products, ALL_LINES)) {
            try {
                products.service(line, OrderService.class).cancelCommandAsync(req);
                cancelled = true;
                break;
            } catch (Exception ex) {
                log.warn("Cancel order warning: {}", ex.getMessage());
            }
        }
        botClient.answerCallbackQuery(null, cancelled ? "撤单指令已提交！" : "撤单失败或订单已完成", !cancelled);
        renderOpenOrders(chatId, messageId, tgUser);
    }

    public void executeCancelAll(long chatId, long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        for (ProductLine line : enabledLines(products, ALL_LINES)) {
            try {
                products.service(line, OrderService.class)
                        .cancelOpenOrders(new CancelOpenOrdersRequest(userId, null, null));
            } catch (Exception ex) {
                log.warn("Cancel all warning on line {}: {}", line, ex.getMessage());
            }
        }
        botClient.answerCallbackQuery(null, "一键全撤指令已发送！", false);
        renderOpenOrders(chatId, messageId, tgUser);
    }
}
