package com.surprising.gateway.provider.telegram.bot.controller;

import com.surprising.gateway.provider.telegram.bot.client.TelegramBotClient;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUpdate;
import com.surprising.gateway.provider.telegram.bot.service.TelegramUpdateDispatcher;
import com.surprising.trading.api.utils.Guards;
import java.util.Map;
import org.slf4j.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/telegram/bot")
public class TelegramBotWebhookController {
    private static final Logger log = LoggerFactory.getLogger(TelegramBotWebhookController.class);
    private final TelegramBotProperties properties;
    private final TelegramBotClient botClient;
    private final TelegramUpdateDispatcher dispatcher;

    public TelegramBotWebhookController(
            TelegramBotProperties properties,
            TelegramBotClient botClient,
            TelegramUpdateDispatcher dispatcher) {
        this.properties = properties;
        this.botClient = botClient;
        this.dispatcher = dispatcher;
    }

    @PostMapping("/webhook")
    public ResponseEntity<String> onWebhookUpdate(
            @RequestHeader(value = "X-Telegram-Bot-Api-Secret-Token", required = false)
                    String secretToken,
            @RequestBody TelegramUpdate update) {
        String secret = properties.getWebhookSecret();
        if (Guards.hasText(secret) && !secret.equals(secretToken)) {
            log.warn("Unauthorized Telegram webhook update attempt. Secret token mismatch!");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body("Forbidden");
        }
        try {
            dispatcher.dispatch(update);
        } catch (Exception ex) {
            log.error(
                    "Unhandled error processing Telegram webhook update: {}", ex.getMessage(), ex);
        }
        return ResponseEntity.ok("OK");
    }

    @PostMapping("/setup-webhook")
    public ResponseEntity<?> setupWebhook(@RequestParam(required = false) String webhookUrl) {
        String url = (Guards.hasText(webhookUrl)) ? webhookUrl : properties.getWebhookUrl();
        if (Guards.isBlank(url)) {
            return ResponseEntity.badRequest()
                    .body(
                            Map.of(
                                    "message",
                                    "webhookUrl is empty and not configured in properties"));
        }
        return ResponseEntity.ok(
                Map.of(
                        "success",
                        botClient.setWebhook(url, properties.getWebhookSecret()),
                        "webhookUrl",
                        url));
    }
}
