package com.surprising.gateway.provider.auth.controller;

import com.surprising.gateway.provider.auth.model.*;
import com.surprising.gateway.provider.auth.model.AuthModels.*;
import com.surprising.gateway.provider.auth.utils.AuthCodeFormats;
import com.surprising.trading.api.utils.Guards;
import java.util.*;

/** HTTP身份及权限输入绑定；账号开关、认证和权限决策留在Service。 */
public final class AuthRequestBinding {
    private static final String USERNAME_PATTERN = "^[A-Za-z0-9_]{3,32}$";

    private AuthRequestBinding() {}

    public static RegisterRequest register(RegisterRequest r) {
        Guards.rejectIf(
                r.password() == null || r.password().length() < 8 || r.password().length() > 128,
                "password length must be 8-128");
        return new RegisterRequest(
                Guards.isBlank(r.username()) ? null : normalizeUsername(r.username()),
                r.password(),
                normalizeEmail(r.email()),
                normalizePhone(r.phone()),
                r.inviteCode());
    }

    public static LoginRequest login(LoginRequest r) {
        Guards.requireNonBlank(r.identifier(), "email, phone or username is required");
        String id = r.identifier().trim();
        String norm =
                id.contains("@")
                        ? normalizeEmail(id)
                        : id.startsWith("+") ? normalizePhone(id) : normalizeUsername(id);
        return new LoginRequest(norm, r.password());
    }

    public static List<String> roles(List<String> values) {
        Guards.rejectIf(Guards.isEmpty(values), "roles are required");
        var codes = new LinkedHashSet<String>();
        values.forEach(v -> codes.add(AuthCodeFormats.role(v)));
        return List.copyOf(codes);
    }

    public static AdminRolePermissionsRequest permissions(AdminRolePermissionsRequest req) {
        var codes = new LinkedHashSet<String>();
        if (req != null && req.permissions() != null)
            req.permissions().forEach(v -> codes.add(AuthCodeFormats.permission(v)));
        return new AdminRolePermissionsRequest(List.copyOf(codes));
    }

    private static String normalizeUsername(String username) {
        String s = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        Guards.rejectIf(
                !s.matches(USERNAME_PATTERN),
                "username must be 3-32 letters, digits or underscore");
        return s;
    }

    private static String normalizeEmail(String email) {
        if (Guards.isBlank(email)) return null;
        String s = email.trim().toLowerCase(Locale.ROOT);
        Guards.rejectIf(s.length() > 254 || !s.contains("@"), "invalid email");
        return s;
    }

    private static String normalizePhone(String phone) {
        if (Guards.isBlank(phone)) return null;
        String s = phone.trim().replace(" ", "").replace("-", "");
        if (!s.matches("\\+[1-9]\\d{7,14}"))
            throw new IllegalArgumentException("phone must use E.164 format");
        return s;
    }
}
