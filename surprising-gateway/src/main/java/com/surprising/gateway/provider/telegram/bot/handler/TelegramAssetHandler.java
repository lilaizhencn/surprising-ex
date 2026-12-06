package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.account.api.model.AccountApiModels.*;
import com.surprising.account.provider.service.AccountService;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramAssetHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramAssetHandler.class);
    private final GatewayProductServices products;
    private final TelegramAuthHandler authHandler;
    private final TelegramBotClient botClient;

    public TelegramAssetHandler(
            GatewayProductServices products,
            TelegramAuthHandler authHandler,
            TelegramBotClient botClient) {
        this.products = products;
        this.authHandler = authHandler;
        this.botClient = botClient;
    }

    public void renderAssets(long chatId, Long messageId, TelegramUser tgUser) {
        long userId = authHandler.resolveUserId(tgUser);
        Map<ProductLine, List<BalanceResponse>> productBalances = new LinkedHashMap<>();
        BigDecimal totalEstUsdt = BigDecimal.ZERO;
        for (ProductLine line : enabledLines(products, ALL_LINES)) {
            List<BalanceResponse> balances = loadLineBalances(userId, line);
            if (balances.isEmpty()) continue;
            productBalances.put(line, balances);
            totalEstUsdt = totalEstUsdt.add(estimateBalancesUsdt(balances));
        }
        StringBuilder sb =
                new StringBuilder(
                        """
                        💰 <b>我的账户资产总览</b>
                        %s
                        📊 <b>稳定币余额汇总:</b> <code>%s USDT</code>
                        👤 <b>UID:</b> <code>%d</code>

                        """
                                .formatted(
                                        DIV,
                                        totalEstUsdt.setScale(2, RoundingMode.HALF_UP),
                                        userId));
        appendAccountBlock(sb, "💳 现货账户 (Spot)", productBalances.get(ProductLine.SPOT));
        appendAccountBlock(
                sb, "📈 U本位永续 (USDT-M)", productBalances.get(ProductLine.LINEAR_PERPETUAL));
        appendAccountBlock(
                sb, "🪙 币本位永续 (Coin-M)", productBalances.get(ProductLine.INVERSE_PERPETUAL));
        sb.append("⏱ <i>更新时间: ").append(nowTime()).append("</i>");
        render(
                botClient,
                chatId,
                messageId,
                sb.toString(),
                kb(
                        row(cb("🔄 刷新资产", "menu:assets"), cb("🔄 资金划转", "menu:transfer")),
                        row(cb("💳 充值", "menu:deposit"), cb("💸 提币", "menu:withdraw")),
                        row(backMain())));
    }

    private List<BalanceResponse> loadLineBalances(long userId, ProductLine line) {
        try {
            BalanceQueryResponse res =
                    products.service(line, AccountService.class).balances(userId);
            return res == null || res.balances() == null ? List.of() : res.balances();
        } catch (Exception ex) {
            log.warn(
                    "Failed to load balances for userId={} line={}: {}",
                    userId,
                    line,
                    ex.getMessage());
            return List.of();
        }
    }

    private static BigDecimal estimateBalancesUsdt(List<BalanceResponse> balances) {
        BigDecimal total = BigDecimal.ZERO;
        for (BalanceResponse b : balances) {
            if ("USDT".equalsIgnoreCase(b.asset()) || "USD".equalsIgnoreCase(b.asset())) {
                total =
                        total.add(
                                BigDecimal.valueOf(b.availableUnits() + b.lockedUnits())
                                        .movePointLeft(8));
            }
        }
        return total;
    }

    private static void appendAccountBlock(
            StringBuilder sb, String title, List<BalanceResponse> list) {
        sb.append("<b>").append(title).append("</b>\n");
        if (Guards.isEmpty(list)) {
            sb.append("  <i>暂无资产</i>\n\n");
            return;
        }
        boolean hasNonZero = false;
        for (BalanceResponse b : list) {
            BigDecimal avail = BigDecimal.valueOf(b.availableUnits()).movePointLeft(8);
            BigDecimal locked = BigDecimal.valueOf(b.lockedUnits()).movePointLeft(8);
            if (avail.compareTo(BigDecimal.ZERO) <= 0 && locked.compareTo(BigDecimal.ZERO) <= 0)
                continue;
            hasNonZero = true;
            sb.append("  • <b>")
                    .append(b.asset())
                    .append("</b>: 可用 <code>")
                    .append(avail.stripTrailingZeros().toPlainString())
                    .append("</code>");
            if (locked.compareTo(BigDecimal.ZERO) > 0)
                sb.append(" | 冻结 <code>")
                        .append(locked.stripTrailingZeros().toPlainString())
                        .append("</code>");
            sb.append("\n");
        }
        if (!hasNonZero) sb.append("  <i>暂无持仓资产 (余额为 0)</i>\n");
        sb.append("\n");
    }
}
