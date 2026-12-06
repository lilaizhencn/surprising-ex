package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class TelegramWebAppInitDataVerifier {
    private static final Logger log = LoggerFactory.getLogger(TelegramWebAppInitDataVerifier.class);
    private static final Duration MAX_AUTH_AGE = Duration.ofHours(24);
    private final ObjectMapper objectMapper;

    public TelegramWebAppInitDataVerifier(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    }

    public record VerifiedUser(
            long telegramId,
            String firstName,
            String lastName,
            String username,
            String languageCode) {
        public String getDisplayName() {
            if (firstName != null && lastName != null) return firstName + " " + lastName;
            if (firstName != null) return firstName;
            return Objects.requireNonNullElse(username, "Telegram User ") + telegramId;
        }
    }

    public Optional<VerifiedUser> verify(String initData, String botToken) {
        if (Guards.isBlank(initData) || Guards.isBlank(botToken)) return Optional.empty();
        try {
            Map<String, String> params = new TreeMap<>();
            String receivedHash = null;
            for (String pair : initData.split("&")) {
                int eq = pair.indexOf('=');
                if (eq < 0) continue;
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                if ("hash".equals(k)) receivedHash = v;
                else params.put(k, v);
            }
            if (Guards.isBlank(receivedHash) || !isFreshAuthDate(params.get("auth_date"))) {
                return Optional.empty();
            }
            String dataCheck =
                    params.entrySet().stream()
                            .map(e -> e.getKey() + "=" + e.getValue())
                            .collect(Collectors.joining("\n"));
            byte[] secretKey =
                    Sha256Digests.hmacSha256(
                            "WebAppData".getBytes(StandardCharsets.UTF_8),
                            botToken.getBytes(StandardCharsets.UTF_8));
            String calcHex =
                    Sha256Digests.hmacSha256Hex(
                            secretKey, dataCheck.getBytes(StandardCharsets.UTF_8));
            if (!Sha256Digests.constantTimeEquals(calcHex, receivedHash.toLowerCase())) {
                log.warn("Telegram WebApp initData hash mismatch!");
                return Optional.empty();
            }
            String userJson = params.get("user");
            if (Guards.isBlank(userJson)) return Optional.empty();
            Map<?, ?> u = objectMapper.readValue(userJson, Map.class);
            return Optional.of(
                    new VerifiedUser(
                            ((Number) u.get("id")).longValue(),
                            (String) u.get("first_name"),
                            (String) u.get("last_name"),
                            (String) u.get("username"),
                            (String) u.get("language_code")));
        } catch (Exception ex) {
            log.error("Failed to verify Telegram WebApp initData: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private static boolean isFreshAuthDate(String raw) {
        if (raw == null) return false;
        try {
            return !Instant.now()
                    .isAfter(Instant.ofEpochSecond(Long.parseLong(raw)).plus(MAX_AUTH_AGE));
        } catch (NumberFormatException ex) {
            return false;
        }
    }
}
