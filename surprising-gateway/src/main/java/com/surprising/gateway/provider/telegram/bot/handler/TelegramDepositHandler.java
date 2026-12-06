package com.surprising.gateway.provider.telegram.bot.handler;

import static com.surprising.gateway.provider.telegram.bot.handler.TelegramHandlerSupport.*;

import com.surprising.gateway.provider.client.CustodyWalletClient;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUser;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.gateway.provider.telegram.bot.service.*;
import com.surprising.trading.api.utils.Guards;
import java.util.Locale;
import java.util.Map;
import org.slf4j.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramDepositHandler {
    private static final Logger log = LoggerFactory.getLogger(TelegramDepositHandler.class);
    private final CustodyWalletClient walletClient;
    private final TelegramAuthHandler authHandler;
    private final TelegramQrCodeService qrCodeService;
    private final TelegramBotClient botClient;
    private final TelegramI18nService i18n;

    public TelegramDepositHandler(
            CustodyWalletClient walletClient,
            TelegramAuthHandler authHandler,
            TelegramQrCodeService qrCodeService,
            TelegramBotClient botClient,
            TelegramI18nService i18n) {
        this.walletClient = walletClient;
        this.authHandler = authHandler;
        this.qrCodeService = qrCodeService;
        this.botClient = botClient;
        this.i18n = i18n;
    }

    public void renderChainSelection(long chatId, Long messageId, TelegramUser tgUser) {
        Locale loc = locale(i18n, tgUser);
        String text =
                t(i18n, "deposit.title", loc, "deposit.title")
                        + "\n"
                        + DIV
                        + "\n"
                        + t(i18n, "deposit.choose_network", loc, "deposit.choose_network")
                        + "\n\n"
                        + "• <b>USDT - TRC20 (Tron)</b>\n"
                        + "• <b>USDT - ERC20 (Ethereum)</b>\n"
                        + "• <b>BTC (Bitcoin)</b>\n";
        render(
                botClient,
                chatId,
                messageId,
                text,
                kb(
                        row(
                                cb("🟢 USDT - TRC20", "deposit:get:TRON"),
                                cb("🔵 USDT - ERC20", "deposit:get:ETHEREUM")),
                        row(cb("🟠 BTC (Bitcoin)", "deposit:get:BITCOIN")),
                        row(cb(t(i18n, "menu.btn.back", loc, "menu.btn.back"), "menu:main"))));
    }

    public void handleGetAddress(long chatId, Long messageId, TelegramUser tgUser, String chain) {
        long userId = authHandler.resolveUserId(tgUser);
        Locale loc = locale(i18n, tgUser);
        String normalizedChain = chain.toUpperCase(Locale.ROOT);
        String address = null;
        try {
            Map<String, Object> res = walletClient.createAddress(userId, normalizedChain, 1L);
            if (res != null && res.get("address") != null) address = res.get("address").toString();
        } catch (Exception ex) {
            log.warn(
                    "Wallet client createAddress failed for userId={} chain={}: {}",
                    userId,
                    normalizedChain,
                    ex.getMessage());
        }
        if (Guards.isBlank(address)) {
            String errorText =
                    "❌ <b>充值地址暂不可用</b>\n"
                            + DIV
                            + "\n网络: <b>"
                            + normalizedChain
                            + "</b>\n托管钱包地址服务当前不可用，请稍后重试。";
            render(
                    botClient,
                    chatId,
                    messageId,
                    errorText,
                    kb(
                            row(
                                    cb(
                                            t(
                                                    i18n,
                                                    "deposit.btn.change_network",
                                                    loc,
                                                    "deposit.btn.change_network"),
                                            "menu:deposit")),
                            row(cb(t(i18n, "menu.btn.back", loc, "menu.btn.back"), "menu:main"))));
            return;
        }
        String caption =
                t(i18n, "deposit.your_address", loc, "deposit.your_address")
                        + "\n"
                        + DIV
                        + "\n"
                        + t(
                                i18n,
                                "deposit.network_label",
                                loc,
                                "deposit.network_label",
                                normalizedChain)
                        + "\n"
                        + t(i18n, "menu.account_uid", loc, "menu.account_uid", userId)
                        + "\n\n"
                        + t(i18n, "deposit.address_label", loc, "deposit.address_label")
                        + "\n<code>"
                        + address
                        + "</code>\n\n"
                        + t(i18n, "deposit.safety_tip", loc, "deposit.safety_tip");
        TelegramInlineKeyboardMarkup markup =
                kb(
                        row(
                                cb(
                                        t(
                                                i18n,
                                                "deposit.btn.change_network",
                                                loc,
                                                "deposit.btn.change_network"),
                                        "menu:deposit"),
                                cb(
                                        t(
                                                i18n,
                                                "deposit.btn.view_assets",
                                                loc,
                                                "deposit.btn.view_assets"),
                                        "menu:assets")),
                        row(cb(t(i18n, "menu.btn.back", loc, "menu.btn.back"), "menu:main")));
        try {
            byte[] qrBytes = qrCodeService.generateQrCodePng(address, 300, 300);
            botClient.sendPhoto(
                    chatId, qrBytes, "deposit_" + normalizedChain + ".png", caption, markup);
        } catch (Exception e) {
            log.error("Failed to send QR code photo: {}", e.getMessage());
            botClient.sendMessage(chatId, caption, markup);
        }
    }
}
