package com.surprising.trading.order.controller;

import com.surprising.gateway.provider.product.GatewayUserIdentity;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.*;
import com.surprising.trading.order.model.OrderDomainModels.FeeSchedulePageQuery;
import com.surprising.trading.order.model.VipTierModels;
import com.surprising.trading.order.service.*;
import java.time.DateTimeException;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Administrative trading fee query and fee-schedule management endpoints. */
@RestController
public class AdminTradingFeeController {
    private static final Pattern TIER_CODE_PATTERN = Pattern.compile("[A-Z0-9][A-Z0-9_-]{0,31}");
    private final TradingFeeService tradingFeeService;
    private final VipTierService vipTierService;

    public AdminTradingFeeController(TradingFeeService tradingFeeService) {
        this(tradingFeeService, null);
    }

    @Autowired
    public AdminTradingFeeController(
            TradingFeeService tradingFeeService,
            @Autowired(required = false) VipTierService vipTierService) {
        this.tradingFeeService = tradingFeeService;
        this.vipTierService = vipTierService;
    }

    @GetMapping("/api/v1/admin/trading/fees/vip/levels")
    public List<Map<String, Object>> vipLevels(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        List<VipTierModels.VipTierDefinition> tiers =
                vipTierService != null ? vipTierService.getVipTiers() : VipTierModels.VIP_TIERS;
        VipTierModels.VipTierDefinition vip0 = tiers.getFirst();
        return tiers.stream()
                .map(t -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("level", t.tierLevel());
                    row.put("name", t.tierCode());
                    row.put("minVolume30d", String.valueOf(t.min30DayVolumeUsd()));
                    row.put("minAssetBalanceUsd", String.valueOf(t.minAssetBalanceUsd()));
                    row.put(
                            "makerFeeDiscountPpm",
                            Math.max(0L, vip0.makerFeeRatePpm() - t.makerFeeRatePpm()));
                    row.put(
                            "takerFeeDiscountPpm",
                            Math.max(0L, vip0.takerFeeRatePpm() - t.takerFeeRatePpm()));
                    row.put("makerFeeRatePpm", t.makerFeeRatePpm());
                    row.put("takerFeeRatePpm", t.takerFeeRatePpm());
                    return row;
                })
                .toList();
    }

    @GetMapping("/api/v1/admin/trading/fees/vip/status")
    public VipTierService.AdminUserVipStatus vipStatus(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam("userId") long userId,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        if (vipTierService == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "VIP tier service unavailable");
        }
        try {
            ProductLine productLine =
                    TradingControllerSupport.productLine(queryProductLine, headerProductLine);
            return vipTierService.getAdminUserVipStatus(userId, productLine);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PostMapping("/api/v1/admin/trading/fees/vip/override")
    public Map<String, Object> overrideVip(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestBody AdminVipOverrideRequest request,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        if (vipTierService == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "VIP tier service unavailable");
        }
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "request is required");
        }
        try {
            Integer level = request.vipLevel() != null ? request.vipLevel() : request.manualLevel();
            Guards.requireNonNull(level, "vipLevel is required");
            ProductLine productLine =
                    request.productLine() != null
                            ? request.productLine()
                            : TradingControllerSupport.productLine(
                                    queryProductLine, headerProductLine);
            VipTierService.AdminUserVipStatus updated =
                    vipTierService.overrideUserVip(
                            request.userId(),
                            level,
                            request.makerFeeRatePpm(),
                            request.takerFeeRatePpm(),
                            request.makerFeeDiscountPpm(),
                            request.takerFeeDiscountPpm(),
                            request.reason(),
                            productLine);
            return Map.of("ok", true, "status", updated);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public record AdminVipOverrideRequest(
            long userId,
            Integer vipLevel,
            Integer manualLevel,
            ProductLine productLine,
            Long makerFeeRatePpm,
            Long takerFeeRatePpm,
            Long makerFeeDiscountPpm,
            Long takerFeeDiscountPpm,
            String reason) {}

    @GetMapping("/api/v1/admin/trading/fees/effective")
    public EffectiveTradingFeeResponse effectiveFee(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam("userId") long userId,
            @RequestParam("instrumentId") String instrumentId,
            @RequestParam(value = "instrumentChangeId", defaultValue = "0") long instrumentChangeId,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        return TradingControllerSupport.effectiveFee(
                tradingFeeService,
                userId,
                instrumentId,
                instrumentChangeId,
                headerProductLine,
                queryProductLine);
    }

    @PostMapping("/api/v1/admin/trading/fees/schedules")
    public FeeScheduleResponse upsertFeeSchedule(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestBody FeeScheduleUpsertRequest request,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        try {
            ProductLine productLine =
                    TradingControllerSupport.productLine(queryProductLine, headerProductLine);
            FeeScheduleUpsertRequest bound =
                    request == null || request.productLine() != null || productLine == null
                            ? request
                            : new FeeScheduleUpsertRequest(
                                    request.feeScheduleId(),
                                    productLine,
                                    request.userId(),
                                    request.instrumentId(),
                                    request.makerFeeRatePpm(),
                                    request.takerFeeRatePpm(),
                                    request.sourceType(),
                                    request.tierCode(),
                                    request.reason(),
                                    request.status(),
                                    request.effectiveTime(),
                                    request.expireTime());
            return tradingFeeService.upsertSchedule(bindSchedule(bound));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/api/v1/admin/trading/fees/schedules")
    public FeeScheduleQueryResponse queryFeeSchedules(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam(value = "userId", defaultValue = "0") long userId,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine,
            @RequestParam(value = "instrumentId", required = false) String instrumentId,
            @RequestParam(value = "status", required = false) FeeScheduleStatus status,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        try {
            return tradingFeeService.querySchedules(
                    TradingControllerSupport.productLine(queryProductLine, headerProductLine),
                    userId,
                    TradingControllerSupport.normalizeOptionalSymbol(instrumentId),
                    status,
                    feePage(limit, cursor, sort));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PostMapping("/api/v1/admin/trading/fees/schedules/{feeScheduleId}/disable")
    public FeeScheduleResponse disableFeeSchedule(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @PathVariable("feeScheduleId") long feeScheduleId,
            @RequestHeader(value = "X-Product-Line", required = false) String headerProductLine,
            @RequestParam(value = "productLine", required = false) String queryProductLine) {
        GatewayUserIdentity.requireAdminUserId(adminUserId);
        try {
            return tradingFeeService.disableSchedule(
                    feeScheduleId,
                    TradingControllerSupport.productLine(queryProductLine, headerProductLine));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    private static FeeScheduleUpsertRequest bindSchedule(FeeScheduleUpsertRequest request) {
        Guards.requireNonNull(request, "fee schedule request is required");
        Guards.rejectIf(
                request.feeScheduleId() == null || request.feeScheduleId() <= 0,
                "feeScheduleId must be positive");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        Guards.requireNonNull(request.productLine(), "productLine is required");
        String symbol = TradingControllerSupport.normalizeOptionalSymbol(request.instrumentId());
        validateFeeRate(request.makerFeeRatePpm(), "makerFeeRatePpm");
        validateFeeRate(request.takerFeeRatePpm(), "takerFeeRatePpm");
        Guards.requireNonBlank(request.reason(), "reason is required");
        Guards.rejectIf(
                Guards.hasText(request.tierCode())
                        && !TIER_CODE_PATTERN
                                .matcher(request.tierCode().trim().toUpperCase())
                                .matches(),
                () -> "invalid tierCode: " + request.tierCode());
        return new FeeScheduleUpsertRequest(
                request.feeScheduleId(),
                request.productLine(),
                request.userId(),
                symbol,
                request.makerFeeRatePpm(),
                request.takerFeeRatePpm(),
                request.sourceType(),
                Guards.isBlank(request.tierCode()) ? null : request.tierCode().trim(),
                request.reason().trim(),
                request.status(),
                request.effectiveTime(),
                request.expireTime());
    }

    private static FeeSchedulePageQuery feePage(int limit, String cursor, String sort) {
        String token =
                Guards.isBlank(sort)
                        ? FeeSchedulePageQuery.Order.UPDATED_DESC.token()
                        : sort.trim();
        FeeSchedulePageQuery.Order order =
                Arrays.stream(FeeSchedulePageQuery.Order.values())
                        .filter(value -> value.token().equals(token))
                        .findFirst()
                        .orElseThrow(
                                () -> new IllegalArgumentException("unsupported sort: " + sort));
        try {
            return new FeeSchedulePageQuery(
                    AdminCursorPage.limit(limit <= 0 ? 100 : limit, 500),
                    AdminCursorPage.decodeCursor(cursor),
                    order);
        } catch (DateTimeException invalid) {
            throw new IllegalArgumentException("invalid cursor", invalid);
        }
    }

    private static void validateFeeRate(long feeRatePpm, String field) {
        Guards.rejectIf(
                feeRatePpm < -1_000_000L || feeRatePpm > 1_000_000L,
                field + " must be within +/- 100%");
    }
}
