package com.surprising.gateway.provider.telegram.bot.client;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.telegram.bot.config.TelegramBotProperties;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.TelegramUpdate;
import com.surprising.gateway.provider.telegram.bot.model.keyboard.TelegramKeyboardModels.TelegramInlineKeyboardMarkup;
import com.surprising.trading.api.utils.Guards;
import java.net.http.HttpClient;
import java.util.*;
import org.slf4j.*;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.*;

@Component
public class TelegramBotClient {
    private static final Logger log = LoggerFactory.getLogger(TelegramBotClient.class);
    private static final String TG_API_BASE = "https://api.telegram.org/bot";
    private final TelegramBotProperties properties;
    private final RestClient restClient;

    public TelegramBotClient(
            TelegramBotProperties properties,
            GatewayProperties gatewayProperties,
            HttpClient gatewayHttpClient) {
        this.properties = properties;
        var factory = new JdkClientHttpRequestFactory(gatewayHttpClient);
        factory.setReadTimeout(gatewayProperties.getHttpClient().getReadTimeout());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public boolean isConfigured() {
        return properties.isConfigured();
    }

    public boolean sendMessage(long chatId, String text, Object replyMarkup) {
        return postJson(
                "sendMessage", htmlBody(chatId, text, replyMarkup), "chatId=" + chatId, false);
    }

    /**
     * Sends one HTML notice. HTTP 429 stays claimed so the worker retries after the stale-claim
     * window.
     */
    public SendOutcome sendHtml(long chatId, String html) {
        if (!isConfigured()) return new SendOutcome(false, false, "telegram bot is not configured");
        try {
            ResponseEntity<String> res =
                    post("sendMessage", htmlBody(chatId, html, null), MediaType.APPLICATION_JSON);
            return res.getStatusCode().is2xxSuccessful()
                    ? new SendOutcome(true, false, null)
                    : new SendOutcome(false, false, "telegram rejected the message");
        } catch (RestClientResponseException ex) {
            String detail = ex.getResponseBodyAsString();
            return new SendOutcome(
                    false,
                    ex.getStatusCode().value() == 429,
                    clip(Guards.isBlank(detail) ? ex.getMessage() : detail));
        } catch (RestClientException ex) {
            return new SendOutcome(false, false, clip(ex.getMessage()));
        }
    }

    public boolean editMessageText(
            long chatId, long messageId, String text, TelegramInlineKeyboardMarkup replyMarkup) {
        Map<String, Object> body = htmlBody(chatId, text, replyMarkup);
        body.put("message_id", messageId);
        return postJson(
                "editMessageText", body, "chatId=" + chatId + ", messageId=" + messageId, false);
    }

    public boolean sendPhoto(
            long chatId, byte[] photoBytes, String filename, String caption, Object replyMarkup) {
        if (!isConfigured()) return false;
        try {
            MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
            body.add("chat_id", chatId);
            if (Guards.hasText(caption)) {
                body.add("caption", caption);
                body.add("parse_mode", "HTML");
            }
            if (replyMarkup != null) body.add("reply_markup", replyMarkup);
            body.add(
                    "photo",
                    new ByteArrayResource(photoBytes) {
                        @Override
                        public String getFilename() {
                            return Objects.requireNonNullElse(filename, "qrcode.png");
                        }
                    });
            return post("sendPhoto", body, MediaType.MULTIPART_FORM_DATA)
                    .getStatusCode()
                    .is2xxSuccessful();
        } catch (RestClientException ex) {
            log.error("Failed to sendPhoto to chatId={}: {}", chatId, ex.getMessage());
            return false;
        }
    }

    public boolean answerCallbackQuery(String callbackQueryId, String text, boolean showAlert) {
        if (Guards.isBlank(callbackQueryId)) return false;
        Map<String, Object> body = new HashMap<>();
        body.put("callback_query_id", callbackQueryId);
        if (Guards.hasText(text)) body.put("text", text);
        body.put("show_alert", showAlert);
        return postJson("answerCallbackQuery", body, "id=" + callbackQueryId, false);
    }

    public boolean setWebhook(String webhookUrl, String secretToken) {
        if (Guards.isBlank(webhookUrl)) return false;
        Map<String, Object> body = new HashMap<>();
        body.put("url", webhookUrl);
        if (Guards.hasText(secretToken)) body.put("secret_token", secretToken);
        return postJson("setWebhook", body, "url=" + webhookUrl, true);
    }

    public boolean setMyCommands(List<BotCommand> commands, String languageCode) {
        if (Guards.isEmpty(commands)) return false;
        Map<String, Object> body = new HashMap<>();
        body.put("commands", commands);
        if (Guards.hasText(languageCode))
            body.put("language_code", languageCode.trim().toLowerCase());
        return postJson("setMyCommands", body, "lang=" + languageCode, true);
    }

    public List<TelegramUpdate> getUpdates(long offset, int limit, int timeoutSec) {
        if (!isConfigured()) return List.of();
        try {
            String url =
                    apiUrl("getUpdates")
                            + "?offset="
                            + offset
                            + "&limit="
                            + limit
                            + "&timeout="
                            + timeoutSec;
            var res = restClient.get().uri(url).retrieve().body(GetUpdatesResponse.class);
            return res != null && res.result() != null ? res.result() : List.of();
        } catch (Exception ex) {
            log.debug("Telegram getUpdates exception: {}", ex.getMessage());
            return List.of();
        }
    }

    private boolean postJson(String method, Map<String, Object> body, String ctx, boolean logResp) {
        if (!isConfigured()) return false;
        try {
            ResponseEntity<String> res = post(method, body, MediaType.APPLICATION_JSON);
            if (logResp) log.info("Telegram {} ({}) response: {}", method, ctx, res.getBody());
            return res.getStatusCode().is2xxSuccessful();
        } catch (RestClientException ex) {
            log.warn("Failed to {} ({}): {}", method, ctx, ex.getMessage());
            return false;
        }
    }

    private ResponseEntity<String> post(String method, Object body, MediaType contentType) {
        return restClient
                .post()
                .uri(apiUrl(method))
                .contentType(contentType)
                .body(body)
                .retrieve()
                .toEntity(String.class);
    }

    private String apiUrl(String method) {
        return TG_API_BASE + properties.getToken() + "/" + method;
    }

    private static Map<String, Object> htmlBody(long chatId, String text, Object replyMarkup) {
        Map<String, Object> body = new HashMap<>();
        body.put("chat_id", chatId);
        body.put("text", text);
        body.put("parse_mode", "HTML");
        body.put("disable_web_page_preview", true);
        if (replyMarkup != null) body.put("reply_markup", replyMarkup);
        return body;
    }

    private static String clip(String value) {
        if (value == null) return "telegram send failed";
        String single = value.replace('\n', ' ').replace('\r', ' ').trim();
        return single.length() <= 300 ? single : single.substring(0, 300);
    }

    public record SendOutcome(boolean accepted, boolean retry, String error) {}

    public record BotCommand(String command, String description) {}

    public record GetUpdatesResponse(boolean ok, List<TelegramUpdate> result) {}
}
