package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.service.*;
import com.surprising.gateway.c2c.utils.*;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

/** 新建请求先独立接收，再调用业务事务。查询与明确停止都不重新发送资金命令。 */
@RestController
@RequestMapping("/api/v1/c2c")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cController {
    public record Publish(
            UUID marketId,
            String side,
            String price,
            String quantity,
            String minFiat,
            String maxFiat,
            List<String> methodCodes,
            List<UUID> paymentAccountIds,
            int paymentWindowSeconds,
            String terms,
            int minCompleted) {}

    public record PublishRequest(
            String requestKey, Publish payload, C2cVerification verification) {}

    public record OrderRequest(String requestKey, UUID quoteId, C2cVerification verification) {}

    public record SubmissionIdentity(String kind, String requestHash) {}

    public record QuoteRequest(
            UUID adId, String amountType, String amount, UUID paymentAccountId) {}

    public record QuickQuoteRequest(
            UUID marketId, String side, String amount, String methodCode, UUID paymentAccountId) {}

    public record PaidRequest(UUID proofId) {}

    public record Reason(String reason) {}

    public record AdAction(String revision, String action, C2cVerification verification) {}

    public record AdEdit(
            String revision,
            String price,
            String minFiat,
            String maxFiat,
            String terms,
            int minCompleted) {}

    public record PaymentSave(
            UUID accountId,
            String revision,
            String fiat,
            String methodCode,
            C2cPaymentAccountInput.Details details,
            C2cVerification verification) {}

    public record PaymentDisable(String revision, C2cVerification verification) {}

    private final C2cAccessService access;
    private final C2cAdService ads;
    private final C2cOrderService orders;
    private final C2cSubmissionService submissions;
    private final C2cQueryService queries;
    private final C2cQuickQuoteService quickQuotes;
    private final C2cPaymentAccountService payments;
    private final ObjectMapper json;

    public C2cController(
            C2cAccessService access,
            C2cAdService ads,
            C2cOrderService orders,
            C2cSubmissionService submissions,
            C2cQueryService queries,
            C2cQuickQuoteService quickQuotes,
            C2cPaymentAccountService payments,
            ObjectMapper json) {
        this.access = access;
        this.ads = ads;
        this.orders = orders;
        this.submissions = submissions;
        this.queries = queries;
        this.quickQuotes = quickQuotes;
        this.payments = payments;
        this.json = json;
    }

    @GetMapping("/markets")
    public Map<String, Object> markets() {
        return queries.markets();
    }

    @GetMapping("/ads")
    public Map<String, Object> offers(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam UUID marketId,
            @RequestParam(defaultValue = "BUY") String side,
            @RequestParam(required = false) String amount,
            @RequestParam(required = false) String methodCode,
            @RequestParam(required = false) Long merchantId,
            @RequestParam(defaultValue = "false") boolean vipOnly,
            @RequestParam(defaultValue = "0") int minCompleted,
            @RequestParam(defaultValue = "0") int minCompletionRate,
            @RequestParam(defaultValue = "3600") int maxPaymentSeconds,
            @RequestParam(defaultValue = "PRICE") String sort,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        access.requireNewTrading();
        var viewer = authorization == null ? null : access.user(authorization);
        requirePage(limit, offset, 50, "筛选或分页参数无效");
        require(
                minCompleted >= 0
                        && minCompleted <= 1000000
                        && minCompletionRate >= 0
                        && minCompletionRate <= 100
                        && maxPaymentSeconds >= 60
                        && maxPaymentSeconds <= 3600
                        && (merchantId == null || merchantId > 0),
                "筛选或分页参数无效");
        require(methodCode == null || methodCode.matches("[A-Z][A-Z0-9_]{0,31}"), "收款方式格式无效");
        var parsedAmount = Guards.isBlank(amount) ? null : C2cMoney.decimal(amount);
        return queries.offers(
                new C2cOfferFilter(
                        marketId,
                        side(side),
                        parsedAmount,
                        methodCode,
                        merchantId,
                        vipOnly,
                        minCompleted,
                        minCompletionRate,
                        maxPaymentSeconds,
                        choice(C2cOfferFilter.Sort.class, sort, "排序方式无效"),
                        limit,
                        offset),
                viewer);
    }

    @GetMapping("/ads/{id}")
    public Map<String, Object> offer(@PathVariable UUID id) {
        access.requireNewTrading();
        return queries.offer(id);
    }

    @GetMapping("/merchants/{userId}")
    public Map<String, Object> merchant(@PathVariable long userId) {
        return queries.merchant(userId);
    }

    @GetMapping("/me/ads")
    public Map<String, Object> myAds(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "100") int limit) {
        var user = access.user(authorization);
        requirePage(limit, 0, 100, "分页数量无效");
        return Map.of("items", queries.myAds(user.userId(), limit));
    }

    @PostMapping("/ads")
    public Map<String, Object> publish(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody PublishRequest request) {
        var user = access.user(authorization);
        requireKey(request.requestKey());
        require(request.payload() != null, "广告资料不完整");
        String hash = Sha256Digests.hex(json.writeValueAsString(request.payload()));
        C2cAdPublish payload;
        try {
            payload = publishParameters(request.payload());
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return submissions.rejectInput(
                    user.userId(), request.requestKey(), "AD_PUBLISH", hash, invalid);
        }
        var codes = C2cVerification.orEmpty(request.verification());
        return submissions.publish(
                user,
                authorization,
                request.requestKey(),
                hash,
                payload,
                codes.emailCode(),
                codes.totpCode());
    }

    @PostMapping("/ads/{id}/status")
    public Map<String, Object> adStatus(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody AdAction request) {
        var user = access.user(authorization);
        var codes = C2cVerification.orEmpty(request.verification());
        return queries.ownAdView(
                ads.status(
                        user,
                        authorization,
                        id,
                        revision(request.revision()),
                        request.action(),
                        codes.emailCode(),
                        codes.totpCode()));
    }

    @PatchMapping("/ads/{id}")
    public Map<String, Object> edit(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody AdEdit request) {
        var user = access.user(authorization);
        return queries.ownAdView(
                ads.edit(
                        user,
                        id,
                        revision(request.revision()),
                        request.price(),
                        request.minFiat(),
                        request.maxFiat(),
                        request.terms(),
                        request.minCompleted()));
    }

    @PostMapping("/quotes")
    public Map<String, Object> quote(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody QuoteRequest request) {
        var user = access.user(authorization);
        access.requireNewTrading();
        return queries.quoteView(
                orders.quote(
                        user,
                        request.adId(),
                        request.amountType(),
                        request.amount(),
                        request.paymentAccountId()));
    }

    @PostMapping("/quotes/quick")
    public Map<String, Object> quick(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody QuickQuoteRequest request) {
        var user = access.user(authorization);
        access.requireNewTrading();
        require(request.marketId() != null, "请选择交易市场");
        var side = side(request.side());
        require(
                request.methodCode() == null
                        || request.methodCode().matches("[A-Z][A-Z0-9_]{0,31}"),
                "收款方式格式无效");
        require(
                side != C2cOfferFilter.Side.SELL || request.paymentAccountId() != null,
                "请先选择本人已审核收款账号");
        return queries.quoteView(
                quickQuotes.quote(
                        user,
                        new C2cQuickQuoteSpec(
                                request.marketId(),
                                side,
                                C2cMoney.decimal(request.amount()),
                                request.methodCode(),
                                request.paymentAccountId())));
    }

    @GetMapping("/quotes/{id}")
    public Map<String, Object> quote(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return queries.quoteView(orders.ownedQuote(access.user(authorization).userId(), id));
    }

    @PostMapping("/orders")
    public Map<String, Object> create(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody OrderRequest request) {
        var user = access.user(authorization);
        requireKey(request.requestKey());
        require(request.quoteId() != null, "请选择有效报价");
        var codes = C2cVerification.orEmpty(request.verification());
        return submissions.create(
                user,
                authorization,
                request.requestKey(),
                request.quoteId(),
                Sha256Digests.hex(request.quoteId().toString()),
                codes.emailCode(),
                codes.totpCode());
    }

    @GetMapping("/orders")
    public Map<String, Object> orders(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(defaultValue = "ONGOING") String state,
            @RequestParam(required = false) UUID marketId,
            @RequestParam(defaultValue = "ALL") String side,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        var user = access.user(authorization);
        requirePage(limit, offset, 100, "分页数量无效");
        return queries.myOrders(
                user.userId(),
                new C2cUserOrderFilter(
                        choice(C2cUserOrderFilter.Scope.class, state, "订单查询条件无效"),
                        marketId,
                        choice(C2cUserOrderFilter.Side.class, side, "订单查询条件无效"),
                        orderId,
                        limit,
                        offset));
    }

    @GetMapping("/orders/{id}")
    public Map<String, Object> order(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        return queries.order(access.user(authorization).userId(), id);
    }

    @PostMapping("/orders/{id}/paid")
    public Map<String, Object> paid(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody PaidRequest request) {
        var user = access.user(authorization);
        orders.paid(user, id, request.proofId());
        return queries.order(user.userId(), id);
    }

    @PostMapping("/orders/{id}/release")
    public Map<String, Object> release(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody C2cVerification verification) {
        var user = access.user(authorization);
        var codes = C2cVerification.orEmpty(verification);
        orders.release(user, authorization, id, codes.emailCode(), codes.totpCode());
        return queries.order(user.userId(), id);
    }

    @PostMapping("/orders/{id}/cancel")
    public Map<String, Object> cancel(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody Reason request) {
        var user = access.user(authorization);
        orders.cancel(user, id, request.reason());
        return queries.order(user.userId(), id);
    }

    @PostMapping("/orders/{id}/appeal")
    public Map<String, Object> appeal(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody Reason request) {
        var user = access.user(authorization);
        return Map.of(
                "appealId",
                orders.appeal(user, id, request.reason()).toString(),
                "order",
                queries.order(user.userId(), id));
    }

    @GetMapping("/submissions/{key}")
    public Map<String, Object> submission(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String key,
            @RequestParam String kind,
            @RequestParam String requestHash) {
        var user = access.user(authorization);
        requireIdentity(key, kind, requestHash);
        return queries.submission(user.userId(), key, kind, requestHash);
    }

    @PostMapping("/submissions/{key}/stop")
    public Map<String, Object> stop(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable String key,
            @RequestBody SubmissionIdentity request) {
        var user = access.user(authorization);
        requireIdentity(key, request.kind(), request.requestHash());
        return submissions.stop(user.userId(), key, request.kind(), request.requestHash());
    }

    @GetMapping("/payment-accounts")
    public Map<String, Object> paymentAccounts(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return Map.of(
                "items",
                payments.list(access.user(authorization).userId()).stream()
                        .map(C2cViews::paymentAccount)
                        .toList());
    }

    @GetMapping("/payment-accounts/{id}")
    public Map<String, Object> paymentAccount(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id) {
        var account = payments.get(access.user(authorization).userId(), id, false);
        var view = new LinkedHashMap<>(C2cViews.paymentAccount(account));
        view.put("details", payments.details(account));
        return view;
    }

    @PostMapping("/payment-accounts")
    public Map<String, Object> savePaymentAccount(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody PaymentSave request) {
        var user = access.user(authorization);
        var d = request.details();
        require(
                request.fiat() != null
                        && request.fiat().matches("[A-Z]{3,8}")
                        && request.methodCode() != null
                        && request.methodCode().matches("[A-Z][A-Z0-9_]{0,31}")
                        && d != null
                        && d.holderName() != null
                        && d.holderName().trim().length() >= 2
                        && d.holderName().length() <= 80
                        && d.accountNumber() != null
                        && d.accountNumber().trim().length() >= 3
                        && d.accountNumber().length() <= 128
                        && (d.bankName() == null || d.bankName().length() <= 120),
                "收款资料不完整");
        var codes = C2cVerification.orEmpty(request.verification());
        return C2cViews.paymentAccount(
                payments.saveVerified(
                        user,
                        request.accountId(),
                        version(request.revision(), true, "版本必须为十进制字符串"),
                        request.fiat(),
                        request.methodCode(),
                        C2cPaymentFormats.input(d),
                        codes.emailCode(),
                        codes.totpCode()));
    }

    @PostMapping("/payment-accounts/{id}/disable")
    public Map<String, Object> disablePaymentAccount(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @PathVariable UUID id,
            @RequestBody PaymentDisable request) {
        var user = access.user(authorization);
        var codes = C2cVerification.orEmpty(request.verification());
        payments.disableVerified(
                user, id, revision(request.revision()), codes.emailCode(), codes.totpCode());
        return Map.of("disabled", true);
    }

    public static C2cAdPublish publishParameters(Publish request) {
        require(request.marketId() != null, "请选择交易市场");
        var side = choice(C2cAdPublish.Side.class, request.side(), "广告方向无效");
        var price = C2cMoney.decimal(request.price());
        var quantity = C2cMoney.decimal(request.quantity());
        var low = C2cMoney.decimal(request.minFiat());
        var high = C2cMoney.decimal(request.maxFiat());
        require(
                price.scale() <= 18
                        && low.compareTo(high) <= 0
                        && request.minCompleted() >= 0
                        && request.minCompleted() <= 1000000
                        && (request.terms() == null || request.terms().length() <= 2000)
                        && request.paymentWindowSeconds() >= 60
                        && request.paymentWindowSeconds() <= 3600,
                "广告价格、限额或交易条件无效");
        require(
                (request.methodCodes() == null
                                || request.methodCodes().stream().noneMatch(Objects::isNull))
                        && (request.paymentAccountIds() == null
                                || request.paymentAccountIds().stream().noneMatch(Objects::isNull)),
                "收付款方式不完整");
        var methods =
                request.methodCodes() == null
                        ? List.<String>of()
                        : request.methodCodes().stream().distinct().sorted().toList();
        var accounts =
                request.paymentAccountIds() == null
                        ? List.<UUID>of()
                        : request.paymentAccountIds().stream().distinct().sorted().toList();
        require(
                !methods.isEmpty()
                        && methods.size() <= 8
                        && methods.stream().allMatch(v -> v.matches("[A-Z][A-Z0-9_]{0,31}")),
                "请选择收付款方式");
        require(
                side != C2cAdPublish.Side.SELL || (!accounts.isEmpty() && accounts.size() <= 8),
                "请选择已审核的收款账号");
        require(side != C2cAdPublish.Side.BUY || accounts.isEmpty(), "买入广告由出售方选择本人收款账号");
        return new C2cAdPublish(
                request.marketId(),
                side,
                price,
                quantity,
                low,
                high,
                methods,
                accounts,
                request.paymentWindowSeconds(),
                request.terms() == null ? "" : request.terms().trim(),
                request.minCompleted());
    }

    private static void requireKey(String key) {
        require(key != null && key.matches("[A-Za-z0-9_-]{16,80}"), "请提供稳定的原请求标识");
    }

    private static void requireIdentity(String key, String kind, String hash) {
        requireKey(key);
        require(
                kind != null
                        && Set.of("AD_PUBLISH", "ORDER_CREATE").contains(kind)
                        && hash != null
                        && hash.matches("[a-f0-9]{64}"),
                "原请求身份无效");
    }

    private static C2cOfferFilter.Side side(String value) {
        return choice(C2cOfferFilter.Side.class, value, "请选择购买或出售");
    }

    public static long revision(String value) {
        return version(value, false, "版本必须为十进制字符串");
    }
}
