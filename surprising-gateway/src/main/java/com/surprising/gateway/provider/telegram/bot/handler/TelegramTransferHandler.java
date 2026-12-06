package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.account.api.model.AccountApiModels.AccountType;
import com.surprising.gateway.provider.model.GatewayModels.ProductTransferCommand;
import com.surprising.gateway.provider.service.ProductTransferService;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.service.TelegramSessionService;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramTransferHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramTransferHandler.class);
    private static final Map<String, String> ACCOUNT_NAMES =
            Map.of(
                    "SPOT",
                    "现货账户",
                    "LINEAR_PERPETUAL",
                    "U本位合约账户",
                    "USDT_PERPETUAL",
                    "U本位合约账户",
                    "INVERSE_PERPETUAL",
                    "币本位合约账户",
                    "COIN_PERPETUAL",
                    "币本位合约账户");
    private final ProductTransferService transferCoordinator;
    private final TelegramAuthHandler authHandler;
    private final TelegramSessionService sessionService;
    private final TelegramBotClient botClient;

    public TelegramTransferHandler(
            ProductTransferService transferCoordinator,
            TelegramAuthHandler authHandler,
            TelegramSessionService sessionService,
            TelegramBotClient botClient) {
        this.transferCoordinator = transferCoordinator;
        this.authHandler = authHandler;
        this.sessionService = sessionService;
        this.botClient = botClient;
    }

    public void renderDirectionSelection(long chatId, Long messageId, TelegramUser tgUser) {
        sessionService.clearState(tgUser.id());
        String text =
                """
                🔄 <b>内部资金免手续费闪电划转</b>
                %s
                请选择您想要进行划转的账户与方向：

                • <b>现货 ➔ U本位合约</b>
                • <b>U本位合约 ➔ 现货</b>
                • <b>现货 ➔ 币本位合约</b>
                • <b>币本位合约 ➔ 现货</b>

                👇 请点击下方按钮选择：\
                """
                        .formatted(DIV);
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb("💳 现货 ➔ 📈 U本位合约", "transfer:dir:SPOT:LINEAR_PERPETUAL:USDT"),
                                cb("📈 U本位合约 ➔ 💳 现货", "transfer:dir:LINEAR_PERPETUAL:SPOT:USDT")),
                        row(
                                cb("💳 现货 ➔ 🪙 币本位合约", "transfer:dir:SPOT:INVERSE_PERPETUAL:BTC"),
                                cb("🪙 币本位合约 ➔ 💳 现货", "transfer:dir:INVERSE_PERPETUAL:SPOT:BTC")),
                        row(backMain())));
    }

    public void startTransferAmountStep(
            long chatId,
            Long messageId,
            TelegramUser tgUser,
            String fromAcc,
            String toAcc,
            String asset) {
        startStep(
                sessionService,
                tgUser.id(),
                TelegramSessionState.Step.TRANSFER_AWAITING_AMOUNT,
                Map.of("from", fromAcc, "to", toAcc, "asset", asset),
                5);
        String text =
                """
                🔢 <b>输入划转金额</b>
                %s
                方向: <b>%s ➔ %s</b>
                划转币种: <b>%s</b>

                请在下方聊天输入框直接回复您要划转的 <b>%s 数量</b>（例如: <code>100</code>）：\
                """
                        .formatted(DIV, accountName(fromAcc), accountName(toAcc), asset, asset);
        render(botClient, chatId, messageId, text, singleRowKb(cb("❌ 取消划转", "menu:transfer")));
    }

    public void handleAmountInput(
            long chatId, TelegramUser tgUser, String amountText, TelegramSessionState state) {
        BigDecimal amount =
                parsePositive(
                        botClient,
                        chatId,
                        amountText,
                        "❌ 划转金额必须大于 0，请重新输入：",
                        "❌ 金额格式无效，请输入有效数字（例如: 100）：");
        if (amount == null) return;
        long userId = authHandler.resolveUserId(tgUser);
        String from = (String) state.getData().get("from"),
                to = (String) state.getData().get("to"),
                asset = (String) state.getData().get("asset");
        var cmd =
                new ProductTransferCommand(
                        userId,
                        "tg_tf_" + UUID.randomUUID().toString().substring(0, 16),
                        parseAccountType(from),
                        parseAccountType(to),
                        asset,
                        amount.movePointRight(8).longValue(),
                        "TG_TRANSFER",
                        "Telegram Bot user quick transfer");
        boolean success = false;
        String errorMsg = null;
        try {
            success = transferCoordinator.transfer(cmd) != null;
        } catch (Exception ex) {
            log.warn("Transfer failed for userId={}: {}", userId, ex.getMessage());
            errorMsg = ex.getMessage();
        }
        sessionService.clearState(tgUser.id());
        if (success) {
            String text =
                    """
                    🎉 <b>资金划转成功！</b>
                    %s
                    转出账户: <b>%s</b>
                    转入账户: <b>%s</b>
                    划转金额: <code>%s %s</code>
                    手续费: <code>0 %s (免费)</code>
                    状态: 🟢 立即到账\
                    """
                            .formatted(
                                    DIV,
                                    accountName(from),
                                    accountName(to),
                                    amount.toPlainString(),
                                    asset,
                                    asset);
            botClient.sendMessage(
                    chatId,
                    text,
                    kb(
                            row(cb("💰 查看账户资产", "menu:assets"), cb("🔄 继续划转", "menu:transfer")),
                            row(backMain())));
        } else {
            botClient.sendMessage(
                    chatId,
                    "❌ <b>资金划转未完成:</b> "
                            + errMsg(errorMsg, "账户余额不足或产品线不可用")
                            + "\n\n请检查转出账户可用余额后重试。",
                    kb(row(cb("🔄 重新划转", "menu:transfer")), row(backMain())));
        }
    }

    static AccountType parseAccountType(String raw) {
        Guards.requireNonBlank(raw, "account type is required");
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        for (AccountType type : AccountType.values()) {
            if (type.name().equals(norm)
                    || type.productLine().map(Enum::name).filter(norm::equals).isPresent())
                return type;
        }
        throw new IllegalArgumentException("Unsupported account type: " + raw);
    }

    private static String accountName(String typeStr) {
        return typeStr == null
                ? ""
                : ACCOUNT_NAMES.getOrDefault(typeStr.toUpperCase(Locale.ROOT), typeStr);
    }
}
