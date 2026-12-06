package com.surprising.gateway.provider.config;

import static com.surprising.gateway.provider.config.ConfigValues.*;

import java.time.Duration;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

@Getter
public class GatewaySecurityProperties {
    private static final List<String> DEFAULT_ADMIN_ROLES =
            List.of("SUPPORT", "ADMIN", "SUPER_ADMIN");

    @Setter
    private List<String> corsAllowedOrigins =
            List.of(
                    "http://localhost:5173",
                    "http://127.0.0.1:5173",
                    "http://localhost:5174",
                    "http://127.0.0.1:5174",
                    "http://localhost:4173",
                    "http://127.0.0.1:4173",
                    "https://ex.tokdou.com");

    @Setter private String userIdHeader = "X-User-Id";
    @Setter private boolean requireIdentityForPrivateRoutes = true;
    private List<String> adminRoles = DEFAULT_ADMIN_ROLES;
    private List<String> adminIpAllowlist = List.of();
    private List<String> trustedProxyIpAllowlist = List.of();
    @Setter private boolean requireApprovalForHighRiskAdminWrites = true;
    private String adminApprovalHeader = "X-Admin-Approval-Id";
    private Duration adminApprovalTtl = Duration.ofMinutes(30);
    @Setter private boolean requireAdminMfa = false;
    @Setter private boolean phoneRegistrationEnabled = false;
    @Setter private boolean requireEmailVerification = true;
    private String resendApiKey = "";
    private String resendFrom = "";
    private String resendBaseUrl = "https://api.resend.com";
    private String verificationCodePepper = "local-dev-verification-pepper-change-me";
    @Setter private boolean simulatedVerificationCodesEnabled = false;
    private Duration verificationCodeTtl = Duration.ofMinutes(10);
    private String mfaSecretEncryptionKey = "";
    @Setter private String issuer = "surprising-ex-gateway";
    @Setter private String jwtSecret = "local-dev-change-me-surprising-ex-gateway-secret-2026";
    @Setter private String internalServiceToken = "";
    @Setter private Duration adminSessionTtl = Duration.ofHours(8);
    @Setter private Duration sessionTokenMaxLifetime = Duration.ofDays(365);
    @Setter private String browserCookieDomain = "";
    @Setter private boolean browserCookieSecure = true;
    @Setter private List<String> adminBrowserAllowedOrigins = List.of("https://ex-api.tokdou.com");
    @Setter private Duration sessionTtl = Duration.ofDays(7);
    @Setter private Duration sessionRenewInterval = Duration.ofMinutes(10);
    @Setter private Duration authLocalCacheTtl = Duration.ofSeconds(4);
    @Setter private Duration authLocalStaleTtl = Duration.ofSeconds(60);
    @Setter private boolean authPersistentSyncOnStart = true;

    public void setAdminRoles(List<String> v) {
        adminRoles = copyList(v, DEFAULT_ADMIN_ROLES);
    }

    public void setAdminIpAllowlist(List<String> v) {
        adminIpAllowlist = copyList(v, List.of());
    }

    public void setTrustedProxyIpAllowlist(List<String> v) {
        trustedProxyIpAllowlist = copyList(v, List.of());
    }

    public void setAdminApprovalHeader(String v) {
        adminApprovalHeader = nonBlank(v, "X-Admin-Approval-Id");
    }

    public void setAdminApprovalTtl(Duration v) {
        adminApprovalTtl = positive(v, Duration.ofMinutes(30));
    }

    public void setResendApiKey(String v) {
        resendApiKey = nonNull(v);
    }

    public void setResendFrom(String v) {
        resendFrom = nonNull(v);
    }

    public void setResendBaseUrl(String v) {
        String base = nonBlank(v, "https://api.resend.com");
        resendBaseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    public void setVerificationCodePepper(String v) {
        verificationCodePepper = nonNull(v);
    }

    public void setVerificationCodeTtl(Duration v) {
        verificationCodeTtl = positive(v, Duration.ofMinutes(10));
    }

    public void setMfaSecretEncryptionKey(String v) {
        mfaSecretEncryptionKey = nonNull(v);
    }
}
