package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.matching.service.MatchingMarketDataService;
import java.math.*;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TelegramMarketHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramMarketHandler.class);
    private final MatchingMarketDataService marketDataService;
    private final TelegramBotClient botClient;

    @Autowired
    public TelegramMarketHandler(
            @Autowired(required = false) MatchingMarketDataService marketDataService,
            TelegramBotClient botClient) {
        this.marketDataService = marketDataService;
        this.botClient = botClient;
    }

    public void renderMarketOverview(long chatId, Long messageId, String symbol) {
        String sym = normalizeSymbol(symbol);
        MarketSnapshot snap = fetchMarketSnapshot(sym);
        DecimalFormat priceFmt = new DecimalFormat("#,##0.00");
        String statusLine =
                snap.bids.isEmpty() && snap.asks.isEmpty()
                        ? "• <b>盘口状态:</b> <i>暂无实时盘口数据</i>\n"
                        : "";
        String text =
                """
                📊 <b>%s 市场行情看板</b>
                %s
                💵 <b>参考中间价:</b> <code>%s</code>
                • <b>盘口买一/卖一:</b> <code>%s / %s</code>
                %s%s
                ⏱ <i>更新时间: %s (UTC+8)</i>
                """
                        .formatted(
                                sym,
                                DIV_LONG,
                                formatUsd(priceFmt, snap.lastPrice),
                                formatUsd(priceFmt, snap.bid1),
                                formatUsd(priceFmt, snap.ask1),
                                statusLine,
                                DIV_LONG,
                                nowTime());
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb("BTC", "market:view:BTC-USDT"),
                                cb("ETH", "market:view:ETH-USDT"),
                                cb("SOL", "market:view:SOL-USDT"),
                                cb("DOGE", "market:view:DOGE-USDT"),
                                cb("XRP", "market:view:XRP-USDT")),
                        row(
                                cb("📖 查看买卖5档盘口", "market:depth:" + sym),
                                cb("🔄 刷新行情", "market:view:" + sym)),
                        row(
                                cb("🟢 快捷买入/做多", "trade:fast:" + sym + ":BUY"),
                                cb("🔴 快捷卖出/做空", "trade:fast:" + sym + ":SELL")),
                        row(backMain())));
    }

    public void renderOrderBookDepth(long chatId, Long messageId, String symbol) {
        String sym = normalizeSymbol(symbol);
        MarketSnapshot snap = fetchMarketSnapshot(sym);
        DecimalFormat priceFmt = new DecimalFormat("#,##0.00"),
                qtyFmt = new DecimalFormat("#,##0.000");
        StringBuilder sb =
                new StringBuilder("📖 <b>" + sym + " L2 盘口买卖 5 档深度</b>\n" + DIV_LONG + "\n");
        if (snap.bids.isEmpty() && snap.asks.isEmpty()) {
            sb.append("<i>当前暂无实时盘口深度数据，请稍后刷新。</i>\n");
        } else {
            String base = sym.contains("-") ? sym.substring(0, sym.indexOf('-')) : sym;
            sb.append("<pre>\n档位   价格 (USD)     数量 (")
                    .append(base)
                    .append(")  深度\n───────────────────────────────────────\n");
            for (int i = snap.asks.size() - 1; i >= 0; i--)
                appendDepthRow(
                        sb, "卖", i + 1, snap.asks.get(i), priceFmt, qtyFmt, snap.maxDepthQty);
            BigDecimal spread =
                    snap.ask1 != null && snap.bid1 != null ? snap.ask1.subtract(snap.bid1) : null;
            sb.append("───────────────────────────────────────\n")
                    .append(
                            String.format(
                                    " 参考价: %s  价差: %s\n",
                                    formatUsd(priceFmt, snap.lastPrice),
                                    spread == null ? "—" : priceFmt.format(spread)))
                    .append("───────────────────────────────────────\n");
            for (int i = 0; i < snap.bids.size(); i++)
                appendDepthRow(
                        sb, "买", i + 1, snap.bids.get(i), priceFmt, qtyFmt, snap.maxDepthQty);
            sb.append("</pre>\n💡 <i>提示: 绿色代表买方挂单厚度，红色代表卖方挂单厚度</i>\n");
        }
        render(
                botClient,
                chatId,
                messageId,
                sb.toString(),
                kb(
                        row(
                                cb("📊 切换行情概览", "market:view:" + sym),
                                cb("🔄 刷新盘口", "market:depth:" + sym)),
                        row(
                                cb("🟢 闪电买多", "trade:fast:" + sym + ":BUY"),
                                cb("🔴 闪电做空", "trade:fast:" + sym + ":SELL")),
                        row(backMain())));
    }

    private static void appendDepthRow(
            StringBuilder sb,
            String side,
            int idx,
            DepthLevel lvl,
            DecimalFormat pf,
            DecimalFormat qf,
            BigDecimal max) {
        int blocks =
                max == null || max.compareTo(BigDecimal.ZERO) <= 0
                        ? 1
                        : Math.min(
                                6,
                                Math.max(
                                        1,
                                        (int)
                                                Math.round(
                                                        lvl.quantity
                                                                        .divide(
                                                                                max,
                                                                                2,
                                                                                RoundingMode
                                                                                        .HALF_UP)
                                                                        .doubleValue()
                                                                * 6)));
        sb.append(
                String.format(
                        "%s%d  %10s  %10s  %s\n",
                        side,
                        idx,
                        pf.format(lvl.price),
                        qf.format(lvl.quantity),
                        "█".repeat(blocks)));
    }

    private static String formatUsd(DecimalFormat pf, BigDecimal v) {
        return v == null ? "—" : "$" + pf.format(v);
    }

    private static String normalizeSymbol(String raw) {
        if (Guards.isBlank(raw)) return "BTC-USDT";
        String s = raw.trim().toUpperCase().replace("/", "-");
        return s.contains("-") ? s : s + "-USDT";
    }

    private MarketSnapshot fetchMarketSnapshot(String symbol) {
        MarketSnapshot snap = new MarketSnapshot();
        if (marketDataService == null) return snap;
        try {
            OrderBookSnapshotResponse book = marketDataService.orderBookSnapshot(symbol, 5);
            if (book == null) return snap;
            appendLevels(book.bids(), snap.bids, snap);
            appendLevels(book.asks(), snap.asks, snap);
            snap.bid1 = snap.bids.isEmpty() ? null : snap.bids.getFirst().price;
            snap.ask1 = snap.asks.isEmpty() ? null : snap.asks.getFirst().price;
            snap.lastPrice =
                    snap.bid1 != null && snap.ask1 != null
                            ? snap.bid1
                                    .add(snap.ask1)
                                    .divide(BigDecimal.TWO, 2, RoundingMode.HALF_UP)
                            : (snap.bid1 != null ? snap.bid1 : snap.ask1);
        } catch (Exception ex) {
            log.debug("Live book not available for {}: {}", symbol, ex.getMessage());
        }
        return snap;
    }

    private static void appendLevels(
            List<OrderBookLevel> src, List<DepthLevel> dst, MarketSnapshot snap) {
        if (src == null) return;
        for (OrderBookLevel l : src) {
            BigDecimal p = BigDecimal.valueOf(l.priceTicks()).movePointLeft(2);
            BigDecimal q = BigDecimal.valueOf(l.quantitySteps()).movePointLeft(4);
            dst.add(new DepthLevel(p, q));
            if (q.compareTo(snap.maxDepthQty) > 0) snap.maxDepthQty = q;
        }
    }

    private record DepthLevel(BigDecimal price, BigDecimal quantity) {}

    private static class MarketSnapshot {
        BigDecimal lastPrice, bid1, ask1, maxDepthQty = BigDecimal.ZERO;
        List<DepthLevel> bids = new ArrayList<>(), asks = new ArrayList<>();
    }
}
