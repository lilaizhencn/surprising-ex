package com.surprising.gateway.provider.client;

import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class CustodyWalletClient {
    private static final String API_PREFIX = "/custody/api/v1";
    private final GatewayProperties properties;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public CustodyWalletClient(
            GatewayProperties properties,
            @Qualifier("custodyWalletRestClient") RestClient restClient,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.restClient = restClient;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> createAddress(long userId, String chain, Long addressVersion) {
        String path = API_PREFIX + "/addresses";
        Map<String, Object> body =
                Map.of(
                        "chainId",
                        requireText(chain, "chain"),
                        "subject",
                        subject(userId),
                        "addressVersion",
                        addressVersion == null ? 1L : addressVersion);
        return exchange(HttpMethod.POST, path, body, Map.class, null);
    }

    public List<Map<String, Object>> chains() {
        return exchange(
                HttpMethod.GET,
                API_PREFIX + "/chains",
                null,
                new ParameterizedTypeReference<>() {},
                null);
    }

    public List<Map<String, Object>> deposits(long userId, String chain, String asset, int limit) {
        String query =
                query(
                        Map.of(
                                "chain",
                                optional(chain),
                                "assetSymbol",
                                optional(asset),
                                "subject",
                                subject(userId),
                                "limit",
                                Integer.toString(Math.max(1, Math.min(limit, 200))),
                                "offset",
                                "0"));
        return ownedHistory(
                userId,
                exchange(
                        HttpMethod.GET,
                        API_PREFIX + "/deposits" + query,
                        null,
                        new ParameterizedTypeReference<>() {},
                        null));
    }

    public List<Map<String, Object>> withdrawals(
            long userId, String chain, String asset, int limit) {
        String query =
                query(
                        Map.of(
                                "chain",
                                optional(chain),
                                "assetSymbol",
                                optional(asset),
                                "subject",
                                subject(userId),
                                "limit",
                                Integer.toString(Math.max(1, Math.min(limit, 200))),
                                "offset",
                                "0"));
        return ownedHistory(
                userId,
                exchange(
                        HttpMethod.GET,
                        API_PREFIX + "/withdrawals" + query,
                        null,
                        new ParameterizedTypeReference<>() {},
                        null));
    }

    private List<Map<String, Object>> ownedHistory(long userId, List<Map<String, Object>> rows) {
        Guards.rejectStateIf(rows == null, "custody wallet history is unavailable");
        String owner = subject(userId);
        // Custody's search parameter is a fuzzy tenant search, not a user ownership boundary.
        return rows.stream()
                .filter(row -> row != null && owner.equals(row.get("subject")))
                .toList();
    }

    public List<Map<String, Object>> withdrawalsByExternalReference(
            String externalReference, String chain, String asset, int limit) {
        return withdrawalsByExternalReference(externalReference, chain, asset, limit, 0);
    }

    public List<Map<String, Object>> withdrawalsByExternalReference(
            String externalReference, String chain, String asset, int limit, int offset) {
        return withdrawalsByExternalReference(
                externalReference, chain, asset, limit, (long) offset);
    }

    public List<Map<String, Object>> withdrawalsByExternalReference(
            String externalReference, String chain, String asset, int limit, long offset) {
        Guards.requireNonBlank(externalReference, "externalReference is required");
        Guards.rejectIf(offset < 0L, "offset must not be negative");
        String query =
                query(
                        Map.of(
                                "chain",
                                optional(chain),
                                "assetSymbol",
                                optional(asset),
                                "externalReference",
                                externalReference.trim(),
                                "limit",
                                Integer.toString(Math.max(1, Math.min(limit, 200))),
                                "offset",
                                Long.toString(offset)));
        return exchange(
                HttpMethod.GET,
                API_PREFIX + "/withdrawals" + query,
                null,
                new ParameterizedTypeReference<>() {},
                null);
    }

    public Map<String, Object> createWithdrawal(
            long userId, Map<String, Object> withdrawal, String idempotencyKey) {
        if (idempotencyKey == null || !idempotencyKey.matches("[A-Za-z0-9._:-]{8,128}")) {
            throw new IllegalArgumentException("Idempotency-Key must be 8-128 safe characters");
        }
        return exchange(
                HttpMethod.POST,
                API_PREFIX + "/withdrawals",
                withdrawal,
                Map.class,
                idempotencyKey);
    }

    public String subject(long userId) {
        Guards.rejectIf(userId <= 0L, "userId must be positive");
        return "user:" + userId;
    }

    String canonicalRequest(
            long timestampSeconds, String nonce, String method, String requestTarget, byte[] body) {
        return timestampSeconds
                + "\n"
                + nonce
                + "\n"
                + method.toUpperCase(Locale.ROOT)
                + "\n"
                + requestTarget
                + "\n"
                + sha256(body == null ? new byte[0] : body);
    }

    String sign(String secret, String canonical) {
        return com.surprising.gateway.provider.support.Sha256Digests.hmacSha256Base64Url(
                secret, canonical);
    }

    private <T> T exchange(
            HttpMethod method,
            String path,
            Object payload,
            Class<T> responseType,
            String idempotencyKey) {
        byte[] body = serialize(payload);
        GatewayProperties.CustodyWallet wallet = properties.getCustodyWallet();
        ensureConfigured(wallet);
        long timestamp = Instant.now().getEpochSecond();
        String nonce = nonce();
        HttpHeaders headers = signedHeaders(wallet, timestamp, nonce, method, path, body);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        try {
            ResponseEntity<T> response =
                    GatewayRestCalls.exchange(
                            restClient,
                            java.net.URI.create(trimTrailingSlash(wallet.getBaseUrl()) + path),
                            method,
                            headers,
                            body,
                            responseType);
            if (response != null
                    && !response.getStatusCode().is2xxSuccessful()
                    && resolvableSubmission(
                            path, idempotencyKey, response.getStatusCode().value())) {
                return responseType.cast(resolveSubmission(payload, idempotencyKey));
            }
            requireSuccess(response, "custody wallet");
            return response.getBody();
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            String responseBody = ex.getResponseBodyAsString();
            if (resolvableSubmission(path, idempotencyKey, status)) {
                return responseType.cast(resolveSubmission(payload, idempotencyKey));
            }
            throw new IllegalStateException("custody wallet request status is unknown", ex);
        } catch (RestClientException ex) {
            throw new IllegalStateException("custody wallet request failed", ex);
        }
    }

    private <T> T exchange(
            HttpMethod method,
            String path,
            Object payload,
            ParameterizedTypeReference<T> responseType,
            String idempotencyKey) {
        byte[] body = serialize(payload);
        GatewayProperties.CustodyWallet wallet = properties.getCustodyWallet();
        ensureConfigured(wallet);
        long timestamp = Instant.now().getEpochSecond();
        String nonce = nonce();
        HttpHeaders headers = signedHeaders(wallet, timestamp, nonce, method, path, body);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        try {
            ResponseEntity<T> response =
                    GatewayRestCalls.exchange(
                            restClient,
                            java.net.URI.create(trimTrailingSlash(wallet.getBaseUrl()) + path),
                            method,
                            headers,
                            body,
                            responseType);
            requireSuccess(response, "custody wallet");
            return response.getBody();
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            String responseBody = ex.getResponseBodyAsString();
            throw new IllegalStateException("custody wallet request status is unknown", ex);
        } catch (RestClientException ex) {
            throw new IllegalStateException("custody wallet request failed", ex);
        }
    }

    private HttpHeaders signedHeaders(
            GatewayProperties.CustodyWallet wallet,
            long timestamp,
            String nonce,
            HttpMethod method,
            String path,
            byte[] body) {
        String canonical = canonicalRequest(timestamp, nonce, method.name(), path, body);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        headers.set("X-Custody-Key", wallet.getApiKey());
        headers.set("X-Custody-Timestamp", Long.toString(timestamp));
        headers.set("X-Custody-Nonce", nonce);
        headers.set("X-Custody-Signature", sign(wallet.getApiSecret(), canonical));
        return headers;
    }

    private byte[] serialize(Object payload) {
        if (payload == null) {
            return new byte[0];
        }
        try {
            return objectMapper.writeValueAsBytes(payload);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("wallet request cannot be serialized", ex);
        }
    }

    private void ensureConfigured(GatewayProperties.CustodyWallet wallet) {
        Guards.rejectStateIf(
                !wallet.isEnabled()
                        || Guards.isBlank(wallet.getBaseUrl())
                        || Guards.isBlank(wallet.getApiKey())
                        || Guards.isBlank(wallet.getApiSecret()),
                "custody wallet integration is not configured");
    }

    private String nonce() {
        byte[] bytes = new byte[18];
        AuthCodeFormats.SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String query(Map<String, String> values) {
        StringBuilder result = new StringBuilder("?");
        values.forEach((key, value) -> {
            if (Guards.hasText(value)) {
                if (result.length() > 1) result.append('&');
                result.append(java.net.URLEncoder.encode(key, StandardCharsets.UTF_8))
                        .append('=')
                        .append(java.net.URLEncoder.encode(value, StandardCharsets.UTF_8));
            }
        });
        return result.length() == 1 ? "" : result.toString();
    }

    private static String sha256(byte[] bytes) {
        return com.surprising.gateway.provider.support.Sha256Digests.hex(bytes);
    }

    private String requireText(String value, String field) {
        Guards.requireNonBlank(value, field + " is required");
        return value.trim().toUpperCase(Locale.ROOT);
    }

    private String optional(String value) {
        return value == null ? "" : value.trim();
    }

    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    private void requireSuccess(ResponseEntity<?> response, String service) {
        if (response == null || !response.getStatusCode().is2xxSuccessful()) {
            int status = response == null ? 0 : response.getStatusCode().value();
            String responseBody = responseBody(response == null ? null : response.getBody());
            throw new IllegalStateException(service + " returned HTTP " + status);
        }
    }

    private String responseBody(Object body) {
        if (body == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JacksonException ex) {
            return String.valueOf(body);
        }
    }

    private boolean resolvableSubmission(String path, String key, int status) {
        return (API_PREFIX + "/withdrawals").equals(path)
                && key != null
                && (status == 400 || status == 409 || status == 422);
    }

    private Map<String, Object> resolveSubmission(Object payload, String key) {
        if (!(payload instanceof Map<?, ?> request))
            throw new IllegalStateException("withdrawal identity is unavailable");
        Map<String, Object> receipt =
                exchange(
                        HttpMethod.POST,
                        API_PREFIX + "/withdrawals/resolve",
                        payload,
                        Map.class,
                        key);
        Guards.rejectStateIf(
                receipt == null
                        || !key.equals(receipt.get("idempotencyKey"))
                        || !withdrawalRequestHash(request).equals(receipt.get("requestHash"))
                        || !java.util.Objects.equals(
                                request.get("externalReference"), receipt.get("externalReference")),
                "custody submission receipt identity does not match withdrawal");
        if ("REJECTED".equals(receipt.get("status"))) {
            throw new CustodyWalletRejectedException(
                    "custody permanently refused withdrawal",
                    422,
                    responseBody(receipt),
                    null,
                    key,
                    withdrawalRequestHash(request));
        }
        if ("ACCEPTED".equals(receipt.get("status"))
                && receipt.get("withdrawal") instanceof Map<?, ?> withdrawal) {
            @SuppressWarnings("unchecked")
            Map<String, Object> accepted = (Map<String, Object>) withdrawal;
            return accepted;
        }
        throw new IllegalStateException("custody submission receipt is incomplete");
    }

    public static String withdrawalRequestHash(Map<?, ?> request) {
        String amount = String.valueOf(request.get("amount")).trim();
        String canonical =
                request.get("fundingSource")
                        + "\n"
                        + request.get("custodyAddressId")
                        + "\n"
                        + String.valueOf(request.get("subject")).trim()
                        + "\n"
                        + String.valueOf(request.get("chain")).trim().toUpperCase(Locale.ROOT)
                        + "\n"
                        + String.valueOf(request.get("assetSymbol")).trim().toUpperCase(Locale.ROOT)
                        + "\n"
                        + String.valueOf(request.get("toAddress")).trim()
                        + "\n"
                        + amount
                        + "\n"
                        + (request.get("externalReference") == null
                                ? "null"
                                : String.valueOf(request.get("externalReference")).trim());
        return sha256(canonical.getBytes(StandardCharsets.UTF_8));
    }

    public static final class CustodyWalletRejectedException extends IllegalStateException {
        private final int status;
        private final String responseBody;
        private final String idempotencyKey;
        private final String requestHash;

        public CustodyWalletRejectedException(String message, int status, Throwable cause) {
            this(message, status, null, cause);
        }

        public CustodyWalletRejectedException(
                String message, int status, String responseBody, Throwable cause) {
            this(message, status, responseBody, cause, null, null);
        }

        private CustodyWalletRejectedException(
                String message,
                int status,
                String responseBody,
                Throwable cause,
                String idempotencyKey,
                String requestHash) {
            super(message, cause);
            this.status = status;
            this.responseBody = responseBody;
            this.idempotencyKey = idempotencyKey;
            this.requestHash = requestHash;
        }

        public boolean matches(String key, Map<String, Object> request) {
            return key.equals(idempotencyKey) && withdrawalRequestHash(request).equals(requestHash);
        }

        public int status() {
            return status;
        }

        public String responseBody() {
            return responseBody;
        }
    }
}
