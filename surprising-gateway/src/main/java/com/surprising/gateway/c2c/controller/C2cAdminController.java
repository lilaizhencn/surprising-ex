package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cAdminReviewModels.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.service.*;
import com.surprising.gateway.c2c.utils.C2cMoney;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin/c2c")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cAdminController {
    public record ConfigurationInput(
            String revision, boolean enabled, int maxActiveAds, String reason) {}

    public record MarketInput(
            UUID marketId,
            String revision,
            String asset,
            String fiat,
            int fiatDecimals,
            boolean enabled,
            String minFiat,
            String maxFiat,
            String minPrice,
            String maxPrice,
            int buyerFeePpm,
            int paymentWindowSeconds,
            int maxOpenOrders,
            boolean requireKyc,
            int vipMinCompleted,
            String reason) {}

    public record MethodInput(
            String code,
            String revision,
            String label,
            boolean enabled,
            List<String> currencies,
            boolean requiresBankName,
            boolean supportsQr,
            String reason) {}

    private static final List<String> ORDER_STATUSES =
            Arrays.stream(C2cOrderStatus.values()).map(Enum::name).toList();
    private final C2cAdminAccessService access;
    private final C2cAdminMarketService markets;
    private final C2cAdminReviewService review;
    private final C2cAdminQueryService queries;
    private final C2cAdminInitializationService initialization;
    private final ObjectMapper json;
    private final C2cAdminRequestBinding requestBinding;

    public C2cAdminController(
            C2cAdminAccessService access,
            C2cAdminMarketService markets,
            C2cAdminReviewService review,
            C2cAdminQueryService queries,
            C2cAdminInitializationService initialization,
            ObjectMapper json,
            C2cAdminRequestBinding requestBinding) {
        this.access = access;
        this.markets = markets;
        this.review = review;
        this.queries = queries;
        this.initialization = initialization;
        this.json = json;
        this.requestBinding = requestBinding;
    }

    @PostMapping("/initialization")
    public Map<String, Object> initialize(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody(required = false) byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    require(body == null || body.length == 0, "账户初始化不接受金额、账户或其他请求正文");
                    return initialization.initialize(auth, req, body);
                });
    }

    @GetMapping("/configuration")
    public Map<String, Object> configuration(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return markets.configuration(auth);
    }

    @PutMapping("/configuration")
    public Map<String, Object> configure(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, ConfigurationInput.class);
                    requireAdminReason(in.reason());
                    require(in.maxActiveAds() >= 1 && in.maxActiveAds() <= 100, "广告限额应为 1 至 100");
                    return markets.configure(
                            auth,
                            req,
                            body,
                            new C2cConfigurationChange(
                                    ver(in.revision(), false), in.enabled(), in.maxActiveAds()));
                });
    }

    @PostMapping("/markets")
    public Map<String, Object> market(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, MarketInput.class);
                    requireAdminReason(in.reason());
                    require(
                            in.asset() != null
                                    && in.asset().matches("[A-Z0-9]{2,20}")
                                    && in.fiat() != null
                                    && in.fiat().matches("[A-Z]{3,8}")
                                    && in.fiatDecimals() >= 0
                                    && in.fiatDecimals() <= 8
                                    && in.buyerFeePpm() >= 0
                                    && in.buyerFeePpm() < 1000000
                                    && in.paymentWindowSeconds() >= 60
                                    && in.paymentWindowSeconds() <= 3600
                                    && in.maxOpenOrders() >= 1
                                    && in.maxOpenOrders() <= 20
                                    && in.vipMinCompleted() >= 0
                                    && in.vipMinCompleted() <= 1000000,
                            "市场准入或费率配置无效");
                    var c =
                            new C2cMarketChange(
                                    in.marketId(),
                                    ver(in.revision(), true),
                                    in.asset(),
                                    in.fiat(),
                                    in.fiatDecimals(),
                                    in.enabled(),
                                    C2cMoney.decimal(in.minFiat()),
                                    C2cMoney.decimal(in.maxFiat()),
                                    C2cMoney.decimal(in.minPrice()),
                                    C2cMoney.decimal(in.maxPrice()),
                                    in.buyerFeePpm(),
                                    in.paymentWindowSeconds(),
                                    in.maxOpenOrders(),
                                    in.requireKyc(),
                                    in.vipMinCompleted());
                    require(
                            c.minFiat().compareTo(c.maxFiat()) <= 0
                                    && c.minFiat().stripTrailingZeros().scale() <= c.fiatDecimals()
                                    && c.maxFiat().stripTrailingZeros().scale() <= c.fiatDecimals()
                                    && c.maxFiat().precision() - c.maxFiat().scale() <= 30
                                    && c.minPrice().compareTo(c.maxPrice()) <= 0
                                    && c.maxPrice().scale() <= 18
                                    && c.minPrice().scale() <= 18
                                    && c.maxPrice().precision() - c.maxPrice().scale() <= 20,
                            "价格或法币限额范围、精度无效");
                    return markets.market(auth, req, body, c);
                });
    }

    @PostMapping("/payment-methods")
    public Map<String, Object> method(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, MethodInput.class);
                    requireAdminReason(in.reason());
                    require(
                            in.code() != null
                                    && in.code().matches("[A-Z][A-Z0-9_]{0,31}")
                                    && Guards.hasText(in.label())
                                    && in.label().length() <= 80
                                    && in.currencies() != null
                                    && in.currencies().size() <= 50
                                    && in.currencies().stream()
                                            .allMatch(v -> v != null && v.matches("[A-Z]{3,8}")),
                            "收款方式资料无效");
                    require(!in.enabled() || !in.currencies().isEmpty(), "请配置适用法币");
                    return markets.method(
                            auth,
                            req,
                            body,
                            new C2cPaymentMethod(
                                    in.code(),
                                    in.label().trim(),
                                    in.enabled(),
                                    in.currencies().stream().distinct().sorted().toList(),
                                    in.requiresBankName(),
                                    in.supportsQr(),
                                    ver(in.revision(), true)));
                });
    }

    @GetMapping("/reconciliation")
    public Map<String, Object> reconciliation(
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return markets.reconciliation(auth);
    }

    @GetMapping("/merchants")
    public C2cPage<C2cAdminViews.Merchant> merchants(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(
                status,
                userId,
                limit,
                offset,
                List.of("PENDING", "APPROVED", "REJECTED", "SUSPENDED", "WITHDRAWN"));
        return queries.merchants(status, userId, limit, offset);
    }

    @PostMapping("/merchants/{id}/review")
    public Map<String, Object> merchantReview(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable long id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, MerchantRequest.class);
                    return review.merchant(
                            auth,
                            req,
                            body,
                            id,
                            new MerchantDecision(
                                    ver(in.revision(), false),
                                    in.decision(),
                                    in.tier(),
                                    requireAdminReason(in.reason())));
                });
    }

    @PostMapping("/merchants/{id}/attributes")
    public Map<String, Object> merchantAttributes(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable long id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, MerchantAttributesRequest.class);
                    String bd = Guards.trimOrNull(in.bdContact());
                    require(bd == null || bd.length() <= 120, "对接商务长度不能超过 120 字符");
                    return review.merchantAttributes(
                            auth,
                            req,
                            body,
                            id,
                            new MerchantAttributesDecision(
                                    ver(in.revision(), false),
                                    in.premiumVerified(),
                                    in.freezeCompensation(),
                                    bd,
                                    requireAdminReason(in.reason())));
                });
    }

    @GetMapping("/payment-accounts")
    public C2cPage<C2cAdminViews.PaymentAccount> accounts(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(
                status,
                userId,
                limit,
                offset,
                List.of("PENDING", "APPROVED", "REJECTED", "DISABLED"));
        return queries.paymentAccounts(status, userId, limit, offset);
    }

    @GetMapping("/payment-accounts/{id}")
    public Map<String, Object> account(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            HttpServletRequest http) {
        return run(auth, http, null, req -> review.paymentDetails(auth, req, id));
    }

    @PostMapping("/payment-accounts/{id}/review")
    public Map<String, Object> accountReview(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, PaymentRequest.class);
                    return review.payment(
                            auth,
                            req,
                            body,
                            id,
                            new PaymentDecision(
                                    ver(in.revision(), false),
                                    in.decision(),
                                    in.identityChecked(),
                                    requireAdminReason(in.reason())));
                });
    }

    @GetMapping("/ads")
    public C2cPage<Map<String, Object>> ads(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) UUID marketId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(
                status,
                userId,
                limit,
                offset,
                List.of("RESERVING", "ACTIVE", "PAUSED", "CLOSING", "CLOSED", "REJECTED"));
        return queries.ads(status, userId, marketId, limit, offset);
    }

    @PostMapping("/ads/{id}/status")
    public Map<String, Object> ad(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, AdRequest.class);
                    return review.ad(
                            auth,
                            req,
                            body,
                            id,
                            new AdDecision(
                                    ver(in.revision(), false),
                                    in.action(),
                                    requireAdminReason(in.reason())));
                });
    }

    @PostMapping("/ads/{id}/close")
    public Map<String, Object> closeAd(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, AdRequest.class);
                    return review.closeAd(
                            auth,
                            req,
                            body,
                            id,
                            new AdDecision(
                                    ver(in.revision(), false),
                                    in.action(),
                                    requireAdminReason(in.reason())));
                });
    }

    @GetMapping("/orders")
    public C2cPage<Map<String, Object>> orders(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) UUID marketId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(status, userId, limit, offset, ORDER_STATUSES);
        return queries.orders(status, userId, orderId, marketId, limit, offset);
    }

    @GetMapping("/orders/{id}")
    public Map<String, Object> order(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        return review.order(auth, id);
    }

    @GetMapping("/orders/{id}/payment")
    public Map<String, Object> payment(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            HttpServletRequest http) {
        return run(auth, http, null, req -> review.orderPayment(auth, req, id));
    }

    @GetMapping("/fund-intents")
    public C2cPage<C2cAdminViews.FundIntent> funds(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID ownerId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(
                status,
                null,
                limit,
                offset,
                List.of("PREPARED", "DEBITED", "CREDITED", "APPLIED", "REJECTED"));
        return queries.funds(status, ownerId, limit, offset);
    }

    @GetMapping("/appeals")
    public C2cPage<C2cAdminViews.Appeal> appeals(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(
                status, null, limit, offset, List.of("OPEN", "REVIEWING", "RESOLVED", "WITHDRAWN"));
        return queries.appeals(status, orderId, limit, offset);
    }

    @PostMapping("/appeals/{id}/decision")
    public Map<String, Object> appeal(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, AppealDecision.class);
                    return review.appeal(
                            auth,
                            req,
                            body,
                            id,
                            new AppealDecision(in.decision(), requireAdminReason(in.reason())));
                });
    }

    @GetMapping("/reports")
    public C2cPage<C2cAdminViews.Report> reports(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Long userId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(status, userId, limit, offset, List.of("OPEN", "REVIEWED", "DISMISSED"));
        return queries.reports(status, userId, limit, offset);
    }

    @PostMapping("/reports/{id}/review")
    public Map<String, Object> report(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, ReportDecision.class);
                    return review.report(
                            auth,
                            req,
                            body,
                            id,
                            new ReportDecision(in.decision(), requireAdminReason(in.reason())));
                });
    }

    @GetMapping("/blacklist-appeals")
    public C2cPage<Map<String, Object>> blacklistAppeals(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.read(auth, false);
        requireAdminList(status, null, limit, offset, List.of("PENDING", "APPROVED", "REJECTED"));
        return review.blacklistAppeals(status, limit, offset);
    }

    @PostMapping("/blacklist-appeals/{userId}/review")
    public Map<String, Object> reviewBlacklistAppeal(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable long userId,
            @RequestBody byte[] body,
            HttpServletRequest http) {
        return run(
                auth,
                http,
                body,
                req -> {
                    var in = read(body, ReportDecision.class);
                    return review.reviewBlacklistAppeal(
                            auth,
                            req,
                            body,
                            userId,
                            new ReportDecision(in.decision(), requireAdminReason(in.reason())));
                });
    }

    private static long ver(String value, boolean zero) {
        return version(value, zero, "请提供十进制版本字符串");
    }

    private <T> T run(
            String auth,
            HttpServletRequest http,
            byte[] body,
            Function<C2cAdminRequest, T> action) {
        return audited(access, requestBinding, auth, http, body, action);
    }

    private <T> T read(byte[] body, Class<T> type) {
        return readJson(json, body, type, "后台请求资料不完整");
    }
}
