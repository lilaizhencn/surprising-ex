package com.surprising.gateway.provider.service;

import com.surprising.gateway.provider.auth.exception.ApiKeyAccessBlockedException;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.service.*;
import com.surprising.gateway.provider.auth.support.ApiKeyRequestBinding;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.math.*;
import java.time.Instant;
import java.util.*;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class OpenApiSupport {
    private final ApiKeyRequestBinding apiKeyRequests;
    private final GatewayApiKeyService apiKeyService;
    private final AuthService authService;
    private final ObjectMapper objectMapper;

    public OpenApiSupport(
            GatewayProperties properties,
            GatewayApiKeyService apiKeyService,
            AuthService authService,
            ObjectMapper objectMapper) {
        this.apiKeyRequests = new ApiKeyRequestBinding(properties);
        this.apiKeyService = apiKeyService;
        this.authService = authService;
        this.objectMapper = objectMapper;
    }

    public ProductLine productLine(HttpServletRequest request) {
        String explicit = request.getHeader("X-Product-Line");
        if (Guards.isBlank(explicit)) explicit = request.getParameter("productLine");
        if (Guards.hasText(explicit)) return ProductLine.valueOf(explicit);
        String path = request.getRequestURI();
        if (path.startsWith("/fapi/")) return ProductLine.LINEAR_PERPETUAL;
        if (path.startsWith("/dapi/")) return ProductLine.INVERSE_PERPETUAL;
        if (path.startsWith("/eapi/")) return ProductLine.OPTION;
        return ProductLine.SPOT;
    }

    public long authenticate(HttpServletRequest request, String permission) {
        return authenticate(request, permission, null);
    }

    public long authenticate(HttpServletRequest request, String permission, byte[] body) {
        String apiKey = request.getHeader("X-MBX-APIKEY");
        if (Guards.hasText(apiKey)) {
            String bearer = request.getHeader(HttpHeaders.AUTHORIZATION);
            Guards.rejectIf(Guards.hasText(bearer), "choose bearer or API key authentication");
            try {
                return apiKeyService.authenticate(apiKeyRequests.bind(request, body), permission);
            } catch (ApiKeyAccessBlockedException ex) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
            }
        }
        try {
            JwtPrincipal principal =
                    authService.authenticateBearer(request.getHeader(HttpHeaders.AUTHORIZATION));
            return principal.userId();
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ex.getMessage(), ex);
        }
    }

    public Map<String, Object> parameters(HttpServletRequest request, byte[] body) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (startsWithJsonObject(body)) {
            request.getParameterMap()
                    .forEach((k, v) -> {
                        if (v != null && v.length > 0) result.put(k, v[0]);
                    });
            readMap(body).forEach(result::putIfAbsent);
        } else {
            apiKeyRequests
                    .formParameters(request, body)
                    .forEach((k, v) -> {
                        if (!v.isEmpty()) result.put(k, v.getFirst());
                    });
        }
        return result;
    }

    private static boolean startsWithJsonObject(byte[] body) {
        if (body == null) return false;
        for (byte b : body) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') return b == '{';
        }
        return false;
    }

    public ResponseEntity<byte[]> json(HttpStatus status, Object value) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(jsonBytes(value));
    }

    public ResponseEntity<byte[]> error(HttpStatus status, int code, String message) {
        return json(
                status,
                Map.of("code", code, "msg", Objects.requireNonNullElse(message, "request failed")));
    }

    private byte[] jsonBytes(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("request cannot be encoded", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(byte[] body) {
        try {
            return objectMapper.readValue(body == null ? new byte[0] : body, Map.class);
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("response is not a JSON object", ex);
        }
    }

    public String required(Map<String, Object> params, String key) {
        String v = first(params, key);
        Guards.requireNonBlank(v, key + " is required");
        return v;
    }

    public String requiredParameter(HttpServletRequest request, String key) {
        String v = request.getParameter(key);
        Guards.requireNonBlank(v, key + " is required");
        return v;
    }

    public String idempotencyKey(
            Map<String, Object> params,
            HttpServletRequest request,
            String errorMessage,
            String... keys) {
        String key = first(params, keys);
        if (key == null) key = request.getHeader("Idempotency-Key");
        Guards.requireNonBlank(key, errorMessage);
        return key.trim();
    }

    public String first(Map<String, Object> params, String... keys) {
        for (String key : keys) {
            Object v = params.get(key);
            if (v != null && !String.valueOf(v).isBlank()) return String.valueOf(v);
        }
        return null;
    }

    public Long longParameter(HttpServletRequest request, String key) {
        String val = request.getParameter(key);
        return (Guards.isBlank(val)) ? null : parseLong(val, key);
    }

    public Long longParameter(Map<String, Object> params, String key) {
        return parseLong(required(params, key), key);
    }

    private static Long parseLong(String value, String key) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(key + " is invalid", ex);
        }
    }

    public long decimalUnits(String value, int scale) {
        try {
            return new BigDecimal(value)
                    .movePointRight(scale)
                    .setScale(0, RoundingMode.UNNECESSARY)
                    .longValueExact();
        } catch (ArithmeticException | NumberFormatException ex) {
            throw new IllegalArgumentException("decimal value does not match symbol precision", ex);
        }
    }

    public String decimalString(long units, int scale) {
        return BigDecimal.valueOf(units, scale).stripTrailingZeros().toPlainString();
    }

    public boolean booleanValue(Object value) {
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    public int capped(String value) {
        if (Guards.isBlank(value)) return 100;
        try {
            return Math.min(1000, Math.max(1, Integer.parseInt(value)));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("limit is invalid", ex);
        }
    }

    public String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    public boolean isKycVerified(KycProfile profile) {
        return profile != null
                && "VERIFIED".equalsIgnoreCase(profile.status())
                && (profile.expiresAt() == null || !profile.expiresAt().isBefore(Instant.now()));
    }
}
