package com.surprising.gateway.provider.auth.utils;

import com.surprising.trading.api.utils.Guards;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/** 合规写入的统一参数校验。 */
public final class ComplianceValidation {
    private static final Set<String> KYC_LEVELS =
            Set.of("NONE", "BASIC", "STANDARD", "ENHANCED", "INSTITUTIONAL");
    private static final Set<String> KYC_STATUSES =
            Set.of("UNVERIFIED", "PENDING", "VERIFIED", "REJECTED", "EXPIRED");
    private static final Set<String> PROVIDERS = Set.of("SELF", "THIRD_PARTY", "SUMSUB", "VERIFF");
    private static final Set<String> THIRD_PARTY_PROVIDERS =
            Set.of("THIRD_PARTY", "SUMSUB", "VERIFF");
    private static final Set<String> AML_STATUSES =
            Set.of("OPEN", "REVIEWING", "CLEARED", "ESCALATED", "RESTRICTED", "CLOSED");
    private static final Set<String> SEVERITIES = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");
    private static final Set<String> APPLICANT_TYPES = Set.of("INDIVIDUAL", "BUSINESS");
    private static final Set<String> FACE_STATUSES = Set.of("NOT_REQUIRED", "PENDING");

    private ComplianceValidation() {}

    private static String requireEnum(
            String value, String fallback, Set<String> allowed, String error) {
        String normalized =
                (fallback == null
                                ? (Objects.requireNonNullElse(value, ""))
                                : defaultString(value, fallback))
                        .trim()
                        .toUpperCase(Locale.ROOT);
        Guards.rejectIf(!allowed.contains(normalized), error);
        return normalized;
    }

    public static String kycLevel(String value) {
        return requireEnum(value, "NONE", KYC_LEVELS, "invalid kycLevel");
    }

    public static String kycStatus(String value) {
        return requireEnum(value, "UNVERIFIED", KYC_STATUSES, "invalid kyc status");
    }

    public static String provider(String value) {
        return requireEnum(
                value, "SELF", PROVIDERS, "provider must be SELF, THIRD_PARTY, SUMSUB, or VERIFF");
    }

    public static String amlStatus(String value) {
        return requireEnum(value, "OPEN", AML_STATUSES, "invalid aml status");
    }

    public static String severity(String value) {
        return requireEnum(value, "MEDIUM", SEVERITIES, "invalid severity");
    }

    public static String applicantType(String value) {
        return requireEnum(
                value, null, APPLICANT_TYPES, "applicantType must be INDIVIDUAL or BUSINESS");
    }

    public static String faceStatus(String value) {
        return requireEnum(
                value,
                "NOT_REQUIRED",
                FACE_STATUSES,
                "faceVerificationStatus may only be NOT_REQUIRED or PENDING");
    }

    public static String providerReference(String provider, String value) {
        String normalized = blankToNull(value);
        Guards.rejectIf(
                THIRD_PARTY_PROVIDERS.contains(provider) && normalized == null,
                "providerReference is required for third-party KYC");
        Guards.rejectIf(
                normalized != null && normalized.length() > 240, "providerReference is too long");
        return normalized;
    }

    public static String country(String value) {
        String normalized = nullableUpper(value);
        if (normalized != null && !normalized.matches("[A-Z]{2}"))
            throw new IllegalArgumentException("country must be ISO-3166 alpha-2");
        return normalized;
    }

    public static String nullableUpper(String value) {
        return Guards.isBlank(value) ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    public static String nullableTag(String value) {
        return Guards.isBlank(value) ? null : tagCode(value);
    }

    public static String tagCode(String value) {
        String normalized = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
        if (!normalized.matches("[A-Z0-9_.:-]{2,64}"))
            throw new IllegalArgumentException("invalid tagCode");
        return normalized;
    }

    public static int riskScore(Integer value) {
        int score = Guards.orElse(value, 0);
        Guards.rejectIf(score < 0 || score > 100, "riskScore must be between 0 and 100");
        return score;
    }

    public static String requiredText(String value, String field) {
        String normalized = blankToNull(value);
        Guards.requireNonNull(normalized, field + " is required");
        return normalized.length() > 2000 ? normalized.substring(0, 2000) : normalized;
    }

    public static String blankToNull(String value) {
        return Guards.isBlank(value) ? null : value.trim();
    }

    public static String defaultString(String value, String fallback) {
        return Guards.isBlank(value) ? fallback : value;
    }

    public static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    public static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    public static Instant nullableInstant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
