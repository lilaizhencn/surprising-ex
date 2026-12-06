package com.surprising.gateway.provider.config;

import static com.surprising.gateway.provider.config.ConfigValues.*;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.annotation.PostConstruct;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.*;

@ConfigurationProperties(prefix = "surprising.gateway")
public class GatewayProperties implements EnvironmentAware {
    private Environment environment = new StandardEnvironment();
    @Getter private String deploymentProfile = "local";
    @Getter @Setter private Security security = new Security();
    @Getter private CustodyWallet custodyWallet = new CustodyWallet();
    @Getter private Withdrawal withdrawal = new Withdrawal();
    @Getter private ProductTransfer productTransfer = new ProductTransfer();
    @Getter private KycDocuments kycDocuments = new KycDocuments();
    @Getter private Kyc kyc = new Kyc();
    @Getter private BinanceApi binanceApi = new BinanceApi();
    @Getter @Setter private HttpClient httpClient = new HttpClient();
    @Getter @Setter private Map<String, BackendRoute> routes = defaultRoutes();
    @Getter @Setter private Map<String, BackendRoute> adminRoutes = defaultAdminRoutes();

    @PostConstruct
    void validateConfiguration() {
        validateProductionSecurityConfiguration();
    }

    void validateProductionSecurityConfiguration() {
        boolean springProd = environment.acceptsProfiles(Profiles.of("production"));
        boolean configProd = "production".equalsIgnoreCase(deploymentProfile);
        if (!springProd && !configProd) return;
        List<String> f = new ArrayList<>();
        check(
                f,
                !springProd || configProd,
                "deployment-profile must remain production when the production Spring profile is"
                        + " active");
        Security sec = orNew(security, Security::new);
        check(
                f,
                sec.isRequireIdentityForPrivateRoutes(),
                "security.require-identity-for-private-routes must be true");
        List<String> origins = sec.getAdminBrowserAllowedOrigins();
        if (Guards.isEmpty(origins))
            f.add("security.admin-browser-allowed-origins must not be empty");
        else
            origins.forEach(o -> {
                requireHttpsUrl(f, "security.admin-browser-allowed-origins", o);
                check(
                        f,
                        !o.contains("*") && !o.endsWith("/"),
                        "security.admin-browser-allowed-origins must contain exact origins");
            });
        check(f, sec.isBrowserCookieSecure(), "security.browser-cookie-secure must be true");
        requireTokenTtl(f, "security.session-ttl", sec.getSessionTtl(), Duration.ofDays(30));
        requireTokenTtl(
                f, "security.admin-session-ttl", sec.getAdminSessionTtl(), Duration.ofHours(8));
        requireTokenTtl(
                f,
                "security.session-token-max-lifetime",
                sec.getSessionTokenMaxLifetime(),
                Duration.ofDays(400));
        check(f, sec.isRequireAdminMfa(), "security.require-admin-mfa must be true");
        validateIpAllowlist(f, "security.admin-ip-allowlist", sec.getAdminIpAllowlist());
        validateIpAllowlist(
                f, "security.trusted-proxy-ip-allowlist", sec.getTrustedProxyIpAllowlist());
        requireSecret(
                f,
                "security.jwt-secret",
                sec.getJwtSecret(),
                32,
                "local-dev-change-me-surprising-ex-gateway-secret-2026");
        requireSecret(
                f,
                "security.verification-code-pepper",
                sec.getVerificationCodePepper(),
                32,
                "local-dev-verification-pepper-change-me");
        requireSecret(
                f, "security.mfa-secret-encryption-key", sec.getMfaSecretEncryptionKey(), 32, null);
        if (sec.isRequireEmailVerification()) {
            requireNonBlank(f, "security.resend-api-key", sec.getResendApiKey());
            requireNonBlank(f, "security.resend-from", sec.getResendFrom());
            requireHttpsUrl(f, "security.resend-base-url", sec.getResendBaseUrl());
        }
        CustodyWallet wallet = orNew(custodyWallet, CustodyWallet::new);
        check(f, wallet.isEnabled(), "custody-wallet.enabled must be true");
        requireHttpsUrl(f, "custody-wallet.base-url", wallet.getBaseUrl());
        requireNonBlank(f, "custody-wallet.api-key", wallet.getApiKey());
        requireNonBlank(f, "custody-wallet.api-secret", wallet.getApiSecret());
        requireNonBlank(f, "custody-wallet.webhook-secret", wallet.getWebhookSecret());
        BackendRoute walletAdmin = adminRoutes == null ? null : adminRoutes.get("wallet-admin");
        check(
                f,
                walletAdmin == null || walletAdmin.hasBasicAuth(),
                "admin-routes.wallet-admin.basic-auth must be configured");
        Withdrawal w = orNew(withdrawal, Withdrawal::new);
        check(
                f,
                isPositive(w.getSingleApprovalThresholdUsdt()),
                "withdrawal.single-approval-threshold-usdt must be positive");
        check(f, isPositive(w.getDailyLimitUsdt()), "withdrawal.daily-limit-usdt must be positive");
        check(
                f,
                isPositive(w.getFailureReconciliationDelay()),
                "withdrawal.failure-reconciliation-delay must be positive");
        KycDocuments docs = orNew(kycDocuments, KycDocuments::new);
        check(f, docs.isEnabled(), "kyc-documents.enabled must be true");
        check(f, "s3".equalsIgnoreCase(docs.getType()), "kyc-documents.type must be s3");
        requireNonBlank(f, "kyc-documents.endpoint", docs.getEndpoint());
        requireNonBlank(f, "kyc-documents.bucket", docs.getBucket());
        requireNonBlank(f, "kyc-documents.region", docs.getRegion());
        requireNonBlank(f, "kyc-documents.access-key", docs.getAccessKey());
        requireNonBlank(f, "kyc-documents.secret-key", docs.getSecretKey());
        Kyc k = orNew(kyc, Kyc::new);
        check(f, !k.isSimulationEnabled(), "kyc.simulation-enabled must be false in production");
        switch (k.getProvider()) {
            case "SUMSUB" -> {
                var s = k.getSumsub();
                requireNonBlank(f, "kyc.sumsub.app-token", s.getAppToken());
                requireSecret(f, "kyc.sumsub.secret-key", s.getSecretKey(), 32, null);
                requireSecret(f, "kyc.sumsub.webhook-secret", s.getWebhookSecret(), 32, null);
                check(
                        f,
                        s.getLevelNames().values().stream().anyMatch(v -> Guards.hasText(v)),
                        "kyc.sumsub.level-names requires at least one configured verification"
                                + " flow");
                requireHttpsUrl(f, "kyc.sumsub.base-url", s.getBaseUrl());
            }
            case "VERIFF" -> {
                var v = k.getVeriff();
                requireNonBlank(f, "kyc.veriff.api-key", v.getApiKey());
                requireSecret(f, "kyc.veriff.shared-secret", v.getSharedSecret(), 32, null);
                requireHttpsUrl(f, "kyc.veriff.base-url", v.getBaseUrl());
                if (Guards.hasText(v.getCallbackUrl()))
                    requireHttpsUrl(f, "kyc.veriff.callback-url", v.getCallbackUrl());
            }
            case "SELF" -> {}
            default -> f.add("kyc.provider must be SUMSUB, VERIFF, or SELF");
        }
        if (!f.isEmpty())
            throw new IllegalStateException(
                    "production gateway security configuration is invalid: "
                            + String.join("; ", f));
    }

    private static void check(List<String> f, boolean ok, String msg) {
        if (!ok) f.add(msg);
    }

    private static boolean isPositive(BigDecimal v) {
        return v != null && v.signum() > 0;
    }

    private static boolean isPositive(Duration v) {
        return v != null && !v.isNegative() && !v.isZero();
    }

    private static void requireNonBlank(List<String> f, String name, String v) {
        check(f, Guards.hasText(v), name + " must be configured");
    }

    private static void requireSecret(
            List<String> f, String name, String v, int minLen, String forbidden) {
        check(
                f,
                Guards.hasText(v) && v.length() >= minLen && !v.equals(forbidden),
                name + " must be a non-default secret of at least " + minLen + " characters");
    }

    private static void validateIpAllowlist(List<String> f, String name, List<String> rules) {
        if (Guards.isEmpty(rules)) {
            f.add(name + " must not be empty");
            return;
        }
        check(
                f,
                rules.stream().noneMatch(r -> Guards.isBlank(r)),
                name + " must not contain blank rules");
        check(
                f,
                rules.stream()
                        .noneMatch(r ->
                                r != null
                                        && ("0.0.0.0/0".equals(r.trim())
                                                || "::/0".equals(r.trim()))),
                name + " must not allow all addresses");
    }

    private static void requireHttpsUrl(List<String> f, String name, String v) {
        try {
            URI uri = URI.create(v);
            check(
                    f,
                    "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null,
                    name + " must be an HTTPS URL with a host");
        } catch (IllegalArgumentException ex) {
            f.add(name + " must be an HTTPS URL with a host");
        }
    }

    private static void requireTokenTtl(List<String> f, String name, Duration ttl, Duration max) {
        check(
                f,
                isPositive(ttl) && ttl.compareTo(max) <= 0,
                name + " must be positive and no longer than " + max);
    }

    @Override
    public void setEnvironment(Environment env) {
        this.environment = orNew(env, StandardEnvironment::new);
    }

    public void setDeploymentProfile(String v) {
        this.deploymentProfile = nonBlankTrim(v, "local");
    }

    public void setBinanceApi(BinanceApi v) {
        this.binanceApi = orNew(v, BinanceApi::new);
    }

    public void setCustodyWallet(CustodyWallet v) {
        this.custodyWallet = orNew(v, CustodyWallet::new);
    }

    public void setWithdrawal(Withdrawal v) {
        this.withdrawal = orNew(v, Withdrawal::new);
    }

    public void setProductTransfer(ProductTransfer v) {
        this.productTransfer = orNew(v, ProductTransfer::new);
    }

    public void setKycDocuments(KycDocuments v) {
        this.kycDocuments = orNew(v, KycDocuments::new);
    }

    public void setKyc(Kyc v) {
        this.kyc = orNew(v, Kyc::new);
    }

    private static Map<String, BackendRoute> defaultRoutes() {
        Map<String, BackendRoute> r = new LinkedHashMap<>();
        r.put("instrument", new BackendRoute("local:", "/api/v1/instruments", false));
        r.put("trading", new BackendRoute("local:", "/api/v1/trading/orders", true));
        r.put("trading-leverage", new BackendRoute("local:", "/api/v1/trading/leverage", true));
        r.put("trading-fees", new BackendRoute("local:", "/api/v1/trading/fees", true));
        r.put("trading-market", new BackendRoute("local:", "/api/v1/trading/market", false));
        r.put(
                "trading-trigger",
                new BackendRoute("local:", "/api/v1/trading/trigger-orders", true));
        r.put("account", new BackendRoute("local:", "/api/v1/accounts", true));
        r.put(
                "market-maker",
                new BackendRoute("http://localhost:9096", "/api/v1/market-maker", true));
        return r;
    }

    private static Map<String, BackendRoute> defaultAdminRoutes() {
        Map<String, BackendRoute> r = new LinkedHashMap<>();
        r.put("instrument", new BackendRoute("local:", "/api/v1/instruments", true));
        r.put("instrument-admin", new BackendRoute("local:", "/api/v1/instruments/admin", true));
        r.put("trading", new BackendRoute("local:", "/api/v1/admin/trading/orders", true));
        r.put("trading-orders", new BackendRoute("local:", "/api/v1/admin/trading/orders", true));
        r.put(
                "trading-leverage",
                new BackendRoute("local:", "/api/v1/admin/trading/leverage", true));
        r.put("trading-fees", new BackendRoute("local:", "/api/v1/admin/trading/fees", true));
        r.put("trading-market", new BackendRoute("local:", "/api/v1/trading/market", true));
        r.put(
                "trading-trigger",
                new BackendRoute("local:", "/api/v1/admin/trading/trigger-orders", true));
        r.put("account", new BackendRoute("local:", "/api/v1/admin/accounts", true));
        r.put("account-public", new BackendRoute("local:", "/api/v1/accounts", true));
        r.put(
                "market-maker",
                new BackendRoute("http://localhost:9096", "/api/v1/admin/market-maker", true));
        return r;
    }

    public static class Security extends GatewaySecurityProperties {}

    public static class CustodyWallet extends GatewayCustodyProperties.CustodyWallet {}

    public static class Withdrawal extends GatewayCustodyProperties.Withdrawal {}

    public static class ProductTransfer extends GatewayCustodyProperties.ProductTransfer {}

    public static class BinanceApi extends GatewayOpenApiProperties.BinanceApi {}

    public static class KycDocuments extends GatewayKycProperties.KycDocuments {}

    public static class Kyc extends GatewayKycProperties.Kyc {}

    public static class Sumsub extends GatewayKycProperties.Sumsub {}

    public static class Veriff extends GatewayKycProperties.Veriff {}

    public static class SymbolScale extends GatewayOpenApiProperties.SymbolScale {}

    @Getter
    @Setter
    public static class HttpClient {
        private Duration connectTimeout = Duration.ofSeconds(1);
        private Duration readTimeout = Duration.ofSeconds(5);
    }

    @Getter
    public static class BackendRoute {
        @Setter private String baseUrl;
        @Setter private String targetPrefix;
        @Setter private boolean privateRoute;
        @Setter private String basicAuthUsername;
        @Setter private String basicAuthPassword;
        private Map<ProductLine, ProductRoute> productRoutes = new LinkedHashMap<>();

        public BackendRoute() {}

        public BackendRoute(String baseUrl, String targetPrefix, boolean privateRoute) {
            this.baseUrl = baseUrl;
            this.targetPrefix = targetPrefix;
            this.privateRoute = privateRoute;
        }

        public boolean hasBasicAuth() {
            return Guards.hasText(basicAuthUsername) && Guards.hasText(basicAuthPassword);
        }

        public void setProductRoutes(Map<ProductLine, ProductRoute> routes) {
            this.productRoutes = routes == null ? Map.of() : Map.copyOf(routes);
        }

        public boolean hasProductRoutes() {
            return productRoutes != null && !productRoutes.isEmpty();
        }

        public BackendRoute resolve(ProductLine productLine) {
            if (productLine == null || !hasProductRoutes()) return this;
            ProductRoute pr = productRoutes.get(productLine);
            if (pr == null) return null;
            BackendRoute r =
                    new BackendRoute(
                            nonBlank(pr.getBaseUrl(), baseUrl),
                            nonBlank(pr.getTargetPrefix(), targetPrefix),
                            privateRoute);
            r.setBasicAuthUsername(
                    pr.getBasicAuthUsername() != null
                            ? pr.getBasicAuthUsername()
                            : basicAuthUsername);
            r.setBasicAuthPassword(
                    pr.getBasicAuthPassword() != null
                            ? pr.getBasicAuthPassword()
                            : basicAuthPassword);
            return r;
        }
    }

    @Getter
    @Setter
    public static class ProductRoute {
        private String baseUrl, targetPrefix, basicAuthUsername, basicAuthPassword;

        public ProductRoute() {}

        public ProductRoute(String baseUrl, String targetPrefix) {
            this.baseUrl = baseUrl;
            this.targetPrefix = targetPrefix;
        }
    }
}
