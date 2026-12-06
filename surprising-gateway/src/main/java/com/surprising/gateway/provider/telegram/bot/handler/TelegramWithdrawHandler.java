package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.reconciliation.EmergencyWithdrawalCircuitBreaker;
import com.surprising.gateway.provider.service.CustodyWithdrawalService;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.gateway.provider.telegram.bot.service.*;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class TelegramWithdrawHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramWithdrawHandler.class);
    private final CustodyWithdrawalService withdrawalService;
    private final TelegramAuthHandler authHandler;
    private final TelegramSessionService sessionService;
    private final TelegramBotSecurityService securityService;
    private final TelegramBotClient botClient;
    private final EmergencyWithdrawalCircuitBreaker circuitBreaker;

    @Autowired
    public TelegramWithdrawHandler(
            CustodyWithdrawalService withdrawalService,
            TelegramAuthHandler authHandler,
            TelegramSessionService sessionService,
            TelegramBotSecurityService securityService,
            TelegramBotClient botClient,
            EmergencyWithdrawalCircuitBreaker circuitBreaker) {
        this.withdrawalService = withdrawalService;
        this.authHandler = authHandler;
        this.sessionService = sessionService;
        this.securityService = securityService;
        this.botClient = botClient;
        this.circuitBreaker = circuitBreaker;
    }

    public void renderChainSelection(long chatId, Long messageId, TelegramUser tgUser) {
        sessionService.clearState(tgUser.id());
        if (circuitBreaker != null && !circuitBreaker.isWithdrawalAllowed()) {
            String text =
                    """
                    🚨 <b>平台资金风控熔断中</b>
                    %s
                    受资金安全与自动对账保护机制拦截，提现通道目前处于临时风控熔断状态。

                    ⚠️ <b>原因:</b> <code>%s</code>
                    技术与风控团队正在核验账目，请稍候重试或关注官方最新公告。\
                    """
                            .formatted(DIV, circuitBreaker.getStopReason());
            render(botClient, chatId, messageId, text, singleRowKb(backMain()));
            return;
        }
        String text =
                """
                💸 <b>发起提币申请</b>
                %s
                请选择您要提现的币种与主链网络：

                • <b>USDT - TRC20</b> (手续费低、秒级到账)
                • <b>USDT - ERC20</b> (以太坊主网)
                • <b>BTC (Bitcoin)</b> (比特币链上转账)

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
                                cb("🟢 USDT - TRC20", "withdraw:step1:TRON:USDT"),
                                cb("🔵 USDT - ERC20", "withdraw:step1:ETHEREUM:USDT")),
                        row(cb("🟠 BTC (Bitcoin)", "withdraw:step1:BITCOIN:BTC")),
                        row(backMain())));
    }

    public void startWithdrawAddressStep(
            long chatId, Long messageId, TelegramUser tgUser, String chain, String asset) {
        startStep(
                sessionService,
                tgUser.id(),
                TelegramSessionState.Step.WITHDRAW_AWAITING_ADDRESS,
                Map.of("chain", chain, "asset", asset),
                10);
        String text =
                """
                📥 <b>第 1 步：输入提币目标地址</b>
                %s
                币种: <b>%s</b> | 网络: <b>%s</b>

                请在下方聊天输入框中直接发送您的 <b>%s 目标收款地址</b>：
                <i>(如需取消，可点击下方取消按钮)</i>\
                """
                        .formatted(DIV, asset, chain, chain);
        render(botClient, chatId, messageId, text, singleRowKb(cb("❌ 取消提币", "menu:withdraw")));
    }

    public void handleAddressInput(
            long chatId, TelegramUser tgUser, String addressText, TelegramSessionState state) {
        String cleanAddress = addressText.trim();
        if (cleanAddress.length() < 10) {
            botClient.sendMessage(chatId, "❌ 输入的地址格式有误，请重新输入有效的提币地址：", null);
            return;
        }
        state.putData("toAddress", cleanAddress);
        sessionService.setState(
                tgUser.id(), TelegramSessionState.Step.WITHDRAW_AWAITING_AMOUNT, state);
        String asset = (String) state.getData().get("asset"),
                chain = (String) state.getData().get("chain");
        String text =
                """
                🔢 <b>第 2 步：输入提币数量</b>
                %s
                币种: <b>%s</b> (%s)
                目标地址: <code>%s</code>

                请在输入框中回复您要提现的 <b>%s 数量</b>（例如: <code>50</code>）：\
                """
                        .formatted(DIV, asset, chain, cleanAddress, asset);
        botClient.sendMessage(chatId, text, singleRowKb(cb("❌ 取消提币", "menu:withdraw")));
    }

    public void handleAmountInput(
            long chatId, TelegramUser tgUser, String amountText, TelegramSessionState state) {
        BigDecimal amount =
                parsePositive(
                        botClient,
                        chatId,
                        amountText,
                        "❌ 提币数量必须大于 0，请重新输入：",
                        "❌ 数量格式无效，请输入正确的纯数字（例如 100 或 50.5）：");
        if (amount == null) return;
        state.putData("amount", amount.toPlainString());
        long userId = authHandler.resolveUserId(tgUser);
        String asset = (String) state.getData().get("asset"),
                chain = (String) state.getData().get("chain"),
                toAddress = (String) state.getData().get("toAddress");
        StringBuilder sb =
                new StringBuilder(
                        """
                        📋 <b>第 3 步：确认提币订单详情</b>
                        %s
                        🪙 <b>提现币种:</b> %s (%s)
                        📍 <b>目标收款地址:</b>
                        <code>%s</code>

                        💵 <b>提现总额:</b> <code>%s %s</code>
                        ⛽ <b>网络手续费:</b> <i>按提交时实时链上配置结算</i>

                        """
                                .formatted(
                                        DIV,
                                        asset,
                                        chain,
                                        toAddress,
                                        amount.toPlainString(),
                                        asset));
        sendSecurityConfirm(
                botClient,
                sessionService,
                chatId,
                tgUser.id(),
                securityService.getSettings(userId).securityMode(),
                state,
                sb,
                "✅ 确认提交提币",
                "withdraw:confirm_execute",
                "❌ 取消提币",
                "❌ 取消",
                "menu:withdraw",
                TelegramSessionState.Step.WITHDRAW_AWAITING_CREDENTIAL,
                "提现");
    }

    public void handleCredentialInput(
            long chatId, TelegramUser tgUser, String credential, TelegramSessionState state) {
        if (!securityService.verifyActionSecurity(
                authHandler.resolveUserId(tgUser), "WITHDRAWAL", credential.trim())) {
            botClient.sendMessage(chatId, "❌ 安全凭证验证失败（密码或验证码错误），请重新输入：", null);
            return;
        }
        executeWithdrawal(chatId, null, tgUser, state);
    }

    public void executeWithdrawal(
            long chatId, Long messageId, TelegramUser tgUser, TelegramSessionState state) {
        if (circuitBreaker != null && !circuitBreaker.isWithdrawalAllowed()) {
            sessionService.clearState(tgUser.id());
            render(
                    botClient,
                    chatId,
                    messageId,
                    "🚨 <b>提币已被风控熔断拦截</b>\n"
                            + DIV
                            + "\n⚠️ <b>原因:</b> <code>"
                            + circuitBreaker.getStopReason()
                            + "</code>",
                    singleRowKb(backMain()));
            return;
        }
        long userId = authHandler.resolveUserId(tgUser);
        String asset = (String) state.getData().get("asset"),
                chain = (String) state.getData().get("chain"),
                toAddress = (String) state.getData().get("toAddress"),
                amountStr = (String) state.getData().get("amount");
        String idempotencyKey = "tg_withdraw_" + UUID.randomUUID().toString().substring(0, 16);
        CustodyWithdrawalService.WithdrawalResponse resp;
        try {
            var req =
                    new CustodyWithdrawalService.WithdrawalRequest(
                            null, chain, asset, toAddress, amountStr, idempotencyKey, null);
            resp = withdrawalService.submit(userId, idempotencyKey, req);
        } catch (Exception ex) {
            log.warn("Withdrawal submission failed for user {}: {}", userId, ex.getMessage());
            sessionService.clearState(tgUser.id());
            render(
                    botClient,
                    chatId,
                    messageId,
                    "❌ <b>提币申请提交失败</b>\n"
                            + DIV
                            + "\n原因: <code>"
                            + errMsg(ex.getMessage(), "服务暂不可用")
                            + "</code>\n请核对余额、地址与限额后重试。",
                    kb(row(cb("🔄 重新发起提币", "menu:withdraw")), row(backMain())));
            return;
        }
        sessionService.clearState(tgUser.id());
        if (resp == null || resp.withdrawalId() == null) {
            render(
                    botClient,
                    chatId,
                    messageId,
                    "❌ <b>提币申请未返回有效回执</b>\n请前往资产页核对记录，切勿重复盲目重试。",
                    kb(row(cb("💰 查看账户资产", "menu:assets")), row(backMain())));
            return;
        }
        String text =
                """
                🎉 <b>提币申请已成功提交！</b>
                %s
                🆔 <b>申请流水号:</b> <code>%s</code>
                🪙 <b>提现币种:</b> <code>%s (%s)</code>
                📍 <b>目标地址:</b> <code>%s</code>
                💵 <b>提现金额:</b> <code>%s %s</code>
                ⚡ <b>当前状态:</b> 🟡 %s

                系统将在区块链网络广播后自动通知您，您可在资产页面随时查看最新状态。\
                """
                        .formatted(
                                DIV,
                                resp.withdrawalId(),
                                asset,
                                chain,
                                toAddress,
                                amountStr,
                                asset,
                                resp.status() != null ? resp.status() : "PROCESSING");
        render(
                botClient,
                chatId,
                messageId,
                text,
                singleRowKb(cb("💰 查看账户资产", "menu:assets"), backMain()));
    }
}
