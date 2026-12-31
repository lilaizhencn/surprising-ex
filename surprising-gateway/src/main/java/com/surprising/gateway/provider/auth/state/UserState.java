package com.surprising.gateway.provider.auth.state;

import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;

/**
 * Valkey 中的用户访问状态（auth:user:{用户ID}）：请求校验需要的状态、角色、权限和被封的 IP/设备。 有有效 API Key 或永久 Telegram
 * 绑定的用户常驻；其余用户跟会话滑动过期。 子账号关系状态和权限一并发布，请求路径只读这里，不回源数据库决定能否交易或划转。
 */
public record UserState(
        long userId,
        String username,
        String email,
        String displayName,
        Instant createdAt,
        String status,
        List<String> roles,
        List<String> permissions,
        Set<String> blockedIps,
        Set<String> blockedDevices,
        boolean hasApiKey,
        boolean telegramBound,
        String subAccountStatus,
        String subAccountPermissions,
        Long subAccountParentUserId) {
    public UserState(
            long userId,
            String username,
            String email,
            String displayName,
            Instant createdAt,
            String status,
            List<String> roles,
            List<String> permissions,
            Set<String> blockedIps,
            Set<String> blockedDevices,
            boolean hasApiKey) {
        this(
                userId,
                username,
                email,
                displayName,
                createdAt,
                status,
                roles,
                permissions,
                blockedIps,
                blockedDevices,
                hasApiKey,
                false,
                null,
                null,
                null);
    }

    public UserState(
            long userId,
            String username,
            String email,
            String displayName,
            Instant createdAt,
            String status,
            List<String> roles,
            List<String> permissions,
            Set<String> blockedIps,
            Set<String> blockedDevices,
            boolean hasApiKey,
            boolean telegramBound) {
        this(
                userId,
                username,
                email,
                displayName,
                createdAt,
                status,
                roles,
                permissions,
                blockedIps,
                blockedDevices,
                hasApiKey,
                telegramBound,
                null,
                null,
                null);
    }

    public boolean isSubAccount() {
        return subAccountParentUserId != null && subAccountParentUserId > 0;
    }

    public boolean subAccountFrozen() {
        return "FROZEN".equalsIgnoreCase(subAccountStatus);
    }

    public boolean subAccountReadOnly() {
        return "READONLY".equalsIgnoreCase(subAccountPermissions);
    }

    public boolean allowsProductLineTrade(com.surprising.product.api.ProductLine productLine) {
        if (!isSubAccount() && (subAccountPermissions == null || subAccountPermissions.isBlank())) {
            return true;
        }
        if (subAccountFrozen() || subAccountReadOnly()) {
            return false;
        }
        if (productLine == null
                || subAccountPermissions == null
                || subAccountPermissions.isBlank()) {
            return true;
        }
        java.util.Set<String> scopes = new java.util.HashSet<>();
        for (String token : subAccountPermissions.split(",")) {
            String trimmed = token.trim().toUpperCase(java.util.Locale.ROOT);
            if (!trimmed.isEmpty()) scopes.add(trimmed);
        }
        if (scopes.contains("TRADE")) {
            return true;
        }
        if (productLine == com.surprising.product.api.ProductLine.SPOT) {
            return scopes.contains("TRADE_SPOT");
        }
        if (productLine.isDerivative()) {
            return scopes.contains("TRADE_CONTRACT");
        }
        return true;
    }

    Map<String, String> toFields() {
        var fields = new HashMap<String, String>();
        if (username != null) fields.put("username", username);
        if (email != null) fields.put("email", email);
        if (displayName != null) fields.put("displayName", displayName);
        if (createdAt != null) fields.put("createdAt", Long.toString(createdAt.toEpochMilli()));
        fields.put("status", Objects.requireNonNullElse(status, ""));
        fields.put("roles", String.join(",", roles));
        fields.put("permissions", String.join(",", permissions));
        fields.put("blockedIps", String.join(",", blockedIps));
        fields.put("blockedDevices", String.join(",", blockedDevices));
        fields.put("hasApiKey", hasApiKey ? "1" : "0");
        fields.put("telegramBound", telegramBound ? "1" : "0");
        fields.put("persistent", hasApiKey || telegramBound ? "1" : "0");
        fields.put("subAccountStatus", Objects.requireNonNullElse(subAccountStatus, ""));
        fields.put("subAccountPermissions", Objects.requireNonNullElse(subAccountPermissions, ""));
        fields.put(
                "subAccountParentUserId",
                subAccountParentUserId == null || subAccountParentUserId <= 0
                        ? ""
                        : Long.toString(subAccountParentUserId));
        return fields;
    }

    static UserState fromFields(long userId, Map<String, String> fields) {
        String status = fields.get("status");
        Guards.rejectIf(
                status == null
                        || !Set.of("NORMAL", "FROZEN", "TRADE_DISABLED", "WITHDRAW_DISABLED")
                                .contains(status),
                "invalid user auth state");
        String createdAt = fields.get("createdAt");
        String subStatus = emptyToNull(fields.get("subAccountStatus"));
        String subPermissions = emptyToNull(fields.get("subAccountPermissions"));
        Guards.rejectIf(
                subStatus != null && !Set.of("ACTIVE", "FROZEN").contains(subStatus),
                "invalid user auth state");
        return new UserState(
                userId,
                fields.get("username"),
                fields.get("email"),
                fields.get("displayName"),
                createdAt == null ? null : Instant.ofEpochMilli(Long.parseLong(createdAt)),
                fields.get("status"),
                split(fields.get("roles")),
                split(fields.get("permissions")),
                new LinkedHashSet<>(split(fields.get("blockedIps"))),
                new LinkedHashSet<>(split(fields.get("blockedDevices"))),
                "1".equals(fields.get("hasApiKey")),
                "1".equals(fields.get("telegramBound")),
                subStatus,
                subPermissions,
                parseParent(fields.get("subAccountParentUserId")));
    }

    private static Long parseParent(String value) {
        if (Guards.isBlank(value)) return null;
        long parent = Long.parseLong(value);
        return parent > 0 ? parent : null;
    }

    private static String emptyToNull(String value) {
        return Guards.isBlank(value) ? null : value;
    }

    private static List<String> split(String value) {
        if (Guards.isEmpty(value)) return List.of();
        return Arrays.asList(value.split(","));
    }
}
