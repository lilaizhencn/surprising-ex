package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient.BotCommand;
import java.util.List;
import java.util.stream.IntStream;
import org.slf4j.*;
import org.springframework.boot.*;
import org.springframework.stereotype.Component;

@Component
public class TelegramBotCommandInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(TelegramBotCommandInitializer.class);
    private static final List<String> CMDS =
            List.of(
                    "start",
                    "assets",
                    "market",
                    "positions",
                    "orders",
                    "trade",
                    "deposit",
                    "withdraw",
                    "transfer",
                    "settings");
    private static final List<String> EN =
            List.of(
                    "Open trading terminal & dashboard",
                    "View multi-account balances & equity",
                    "Realtime quotes & orderbook depth",
                    "Manage active derivative contracts",
                    "View open orders and fast cancel",
                    "Fast trade on spot and perpetual",
                    "Deposit crypto (TRC20, ERC20, BTC)",
                    "Withdraw crypto with security PIN",
                    "Transfer funds between accounts",
                    "Security verification and language");
    private static final List<String> ZH =
            List.of(
                    "打开交易终端与主控制台",
                    "查看多账户资产与实时估值",
                    "查看实时盘口与深度行情",
                    "管理合约持仓与一键平仓",
                    "查看活跃挂单与撤单",
                    "快捷现货与合约交易",
                    "快速充值 (TRC20, ERC20, BTC)",
                    "安全链上提币",
                    "资金划转 (现货/合约)",
                    "安全确认级别与多语言设置");
    private static final List<String> RU =
            List.of(
                    "Торговый терминал и главное меню",
                    "Балансы активов и оценка",
                    "Рыночные котировки и книга ордеров",
                    "Управление позициями деривативов",
                    "Активные ордера и быстрая отмена",
                    "Быстрая торговля (Спот/Фьючерсы)",
                    "Ввод средств (TRC20, ERC20, BTC)",
                    "Вывод средств с подтверждением",
                    "Перевод между счетами платформы",
                    "Безопасность и настройки языка");
    private final TelegramBotClient botClient;

    public TelegramBotCommandInitializer(TelegramBotClient botClient) {
        this.botClient = botClient;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!botClient.isConfigured()) {
            log.debug("Telegram Bot token not configured, skipping native command registration.");
            return;
        }
        try {
            List<BotCommand> en = commands(EN);
            botClient.setMyCommands(en, null);
            botClient.setMyCommands(en, "en");
            botClient.setMyCommands(commands(ZH), "zh");
            botClient.setMyCommands(commands(RU), "ru");
            log.info("✓ Telegram native bot commands registered successfully for EN, ZH, and RU.");
        } catch (Exception ex) {
            log.warn("Failed to register Telegram bot commands: {}", ex.getMessage());
        }
    }

    private static List<BotCommand> commands(List<String> descs) {
        return IntStream.range(0, CMDS.size())
                .mapToObj(i -> new BotCommand(CMDS.get(i), descs.get(i)))
                .toList();
    }
}
