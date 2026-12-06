package com.surprising.gateway.provider.service;

import com.surprising.asset.service.AssetConfigurationService;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.repository.CustodyWalletWebhookRepository;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.*;

@Service
@RequiredArgsConstructor
public class CustodyWalletWebhookService {
    private static final long MAX_CLOCK_SKEW_SECONDS = 300L;
    private static final String DEPOSIT_CONFIRMED = "DEPOSIT.CONFIRMED";
    private static final String DEPOSIT_REORGED = "DEPOSIT.REORGED";
    private final GatewayProperties properties;
    private final CustodyWalletWebhookRepository repository;
    private final CustodyWithdrawalService withdrawalService;
    private final GatewayProductServices products;
    private final ObjectMapper objectMapper;
    private final AssetConfigurationService assets;

    public void handle(
            String eventId, String eventType, String timestamp, String signature, byte[] body) {
        var webhook = validateWebhook(eventId, eventType, timestamp, signature, body, false);
        var claim =
                repository.claim(
                        webhook.eventId(),
                        webhook.eventType(),
                        Sha256Digests.hex(webhook.rawBody()),
                        Instant.now());
        if (claim == CustodyWalletWebhookRepository.ClaimResult.PROCESSED) return;
        Guards.rejectStateIf(
                claim == CustodyWalletWebhookRepository.ClaimResult.IN_PROGRESS,
                "wallet webhook event is already being processed");
        try {
            if (webhook.eventType().startsWith("WITHDRAWAL."))
                withdrawalService.handleWebhook(
                        webhook.eventId(), webhook.eventType(), webhook.event());
            else if (DEPOSIT_CONFIRMED.equals(webhook.eventType())
                    || DEPOSIT_REORGED.equals(webhook.eventType()))
                postSpotAdjustment(webhook.eventId(), webhook.eventType(), webhook.event());
            repository.markProcessed(webhook.eventId(), Instant.now());
        } catch (RuntimeException ex) {
            repository.markFailed(webhook.eventId(), ex.getMessage(), Instant.now());
            throw ex;
        }
    }

    public Map<String, String> verificationChallenge(
            String eventId, String eventType, String timestamp, String signature, byte[] body) {
        var webhook = validateWebhook(eventId, eventType, timestamp, signature, body, true);
        Map<String, Object> data = mapValue(webhook.event().get("data"), "wallet webhook data");
        return Map.of("challenge", stringValue(data.get("challenge"), "wallet webhook challenge"));
    }

    private ValidatedWebhook validateWebhook(
            String eventId,
            String eventType,
            String timestamp,
            String signature,
            byte[] body,
            boolean verificationOnly) {
        var wallet = properties.getCustodyWallet();
        Guards.rejectStateIf(
                !wallet.isEnabled() || Guards.isBlank(wallet.getWebhookSecret()),
                "custody wallet webhook is not configured");
        if (isBlank(eventId) || isBlank(eventType) || isBlank(timestamp) || isBlank(signature))
            throw new IllegalArgumentException("wallet webhook headers are required");
        String normId = eventId.trim();
        String normType = eventType.trim().toUpperCase(Locale.ROOT);
        Guards.rejectIf(
                !eventId.equals(normId)
                        || !eventType.equals(normType)
                        || (verificationOnly && !"WEBHOOK.VERIFICATION".equals(normType)),
                verificationOnly
                        ? "wallet webhook verification identity is invalid"
                        : "wallet webhook identity headers must be normalized");
        long eventTs = parseTimestamp(timestamp);
        Guards.rejectIf(
                Math.abs(Instant.now().getEpochSecond() - eventTs) > MAX_CLOCK_SKEW_SECONDS,
                "wallet webhook timestamp is outside the allowed window");
        byte[] rawBody = body == null ? new byte[0] : body;
        String expected = signature(wallet.getWebhookSecret(), normId, normType, eventTs, rawBody);
        Guards.rejectIf(
                !Sha256Digests.constantTimeEquals(expected, signature),
                "wallet webhook signature is invalid");
        Map<String, Object> event = readEvent(rawBody);
        Guards.rejectIf(
                !normId.equals(identityValue(event.get("id"), "wallet webhook id")),
                verificationOnly
                        ? "wallet webhook identity does not match its payload"
                        : "wallet webhook event id does not match its payload");
        Guards.rejectIf(
                !normType.equals(identityValue(event.get("type"), "wallet webhook event type")),
                verificationOnly
                        ? "wallet webhook identity does not match its payload"
                        : "wallet webhook event type does not match its payload");
        return new ValidatedWebhook(normId, normType, rawBody, event);
    }

    String signature(String secret, String eventId, String eventType, long timestamp, byte[] body) {
        byte[] prefix =
                (timestamp + "." + eventId + "." + eventType + ".")
                        .getBytes(StandardCharsets.UTF_8);
        byte[] message = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, message, 0, prefix.length);
        System.arraycopy(body, 0, message, prefix.length, body.length);
        return "v1="
                + Sha256Digests.hmacSha256Base64Url(
                        secret.getBytes(StandardCharsets.UTF_8), message);
    }

    private void postSpotAdjustment(String eventId, String eventType, Map<String, Object> event) {
        Map<String, Object> data = mapValue(event.get("data"), "wallet webhook data");
        long userId = userId(stringValue(data.get("subject"), "wallet webhook subject"));
        String asset =
                stringValue(data.get("asset"), "wallet webhook asset").toUpperCase(Locale.ROOT);
        String amount =
                stringValue(
                        data.get(
                                DEPOSIT_REORGED.equals(eventType)
                                        ? "reversedAmount"
                                        : "availableAmount"),
                        "");
        if (amount.isBlank()) amount = stringValue(data.get("amount"), "wallet webhook amount");
        long units = assets.amountUnits(asset, amount);
        if (DEPOSIT_REORGED.equals(eventType)) units = Math.negateExact(units);
        CustodyWithdrawalService.adjustSpotBalance(
                products,
                userId,
                asset,
                units,
                "custody-wallet:" + eventId + ":" + eventType.toLowerCase(Locale.ROOT),
                "custody wallet " + eventType);
    }

    private Map<String, Object> readEvent(byte[] body) {
        try {
            Map<String, Object> event =
                    objectMapper
                            .readerFor(Map.class)
                            .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                            .readValue(body);
            Guards.requireNonNull(event, "wallet webhook body must be a JSON object");
            return event;
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("wallet webhook body is invalid JSON", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Object value, String field) {
        if (!(value instanceof Map<?, ?> map))
            throw new IllegalArgumentException(field + " is required");
        return (Map<String, Object>) map;
    }

    private static String stringValue(Object value, String field) {
        String r = value == null ? "" : String.valueOf(value).trim();
        Guards.rejectIf(r.isBlank() && !field.isBlank(), () -> field + " is required");
        return r;
    }

    private static String identityValue(Object value, String field) {
        if (!(value instanceof String r) || r.isBlank())
            throw new IllegalArgumentException(field + " is required");
        return r;
    }

    private static long userId(String subject) {
        Guards.rejectIf(!subject.startsWith("user:"), "wallet webhook subject is invalid");
        try {
            long id = Long.parseLong(subject.substring(5));
            if (id <= 0L) throw new NumberFormatException();
            return id;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("wallet webhook subject is invalid", ex);
        }
    }

    private static long parseTimestamp(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("wallet webhook timestamp is invalid", ex);
        }
    }

    private static boolean isBlank(String v) {
        return Guards.isBlank(v);
    }

    private record ValidatedWebhook(
            String eventId, String eventType, byte[] rawBody, Map<String, Object> event) {}
}
