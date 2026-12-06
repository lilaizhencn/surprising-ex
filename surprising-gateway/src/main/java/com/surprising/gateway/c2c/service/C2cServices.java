package com.surprising.gateway.c2c.service;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.provider.auth.model.AuthModels.KycProfile;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.trading.api.utils.Guards;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;

final class C2cServices {
    private C2cServices() {}

    static void require(boolean condition, String message) {
        Guards.rejectIf(!condition, message);
    }

    static void conflictIf(boolean condition, String message) {
        if (condition) throw C2cProblem.conflict(message);
    }

    static void forbidIf(boolean condition, String message) {
        if (condition) throw C2cProblem.forbidden(message);
    }

    static void lockUser(GatewayUserRepository users, long userId, RuntimeException failure) {
        if (!users.lockForNoKeyUpdate(userId)) throw failure;
    }

    static boolean isKycValid(KycProfile kyc) {
        return kyc != null
                && "VERIFIED".equals(kyc.status())
                && (kyc.expiresAt() == null || kyc.expiresAt().isAfter(Instant.now()));
    }

    static void requireValidKyc(ComplianceService compliance, long userId, String message) {
        conflictIf(!isKycValid(compliance.kyc(userId)), message);
    }

    static String requireNonBlank(String value, int maxLen, String message) {
        require(Guards.hasText(value) && value.length() <= maxLen, message);
        return value.trim();
    }

    static <T, R> C2cPage<R> page(List<T> rows, int limit, int offset, Function<T, R> mapper) {
        return new C2cPage<>(
                rows.stream().limit(limit).map(mapper).toList(), rows.size() > limit, offset);
    }

    static <T, R> Map<String, Object> pageMap(
            List<T> rows, int limit, int offset, Function<T, R> mapper, boolean withServerTime) {
        var items = rows.stream().limit(limit).map(mapper).toList();
        return withServerTime
                ? Map.of(
                        "items",
                        items,
                        "hasMore",
                        rows.size() > limit,
                        "offset",
                        offset,
                        "serverTime",
                        Instant.now().toString())
                : Map.of("items", items, "hasMore", rows.size() > limit, "offset", offset);
    }
}
