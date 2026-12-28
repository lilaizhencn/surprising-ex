package com.surprising.risk.provider.controller;

import com.surprising.instrument.api.math.OptionPortfolioMarginCalculator;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.risk.api.RiskApiPaths;
import com.surprising.risk.api.model.RiskApiModels.*;
import com.surprising.risk.provider.model.RiskRuleModels.RiskRuleUpdateCommand;
import com.surprising.risk.provider.service.*;
import com.surprising.risk.provider.service.RiskAeronGateway.RiskScanControlConflictException;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.service.PriceBandOrderSweeper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RiskController {
    private final RiskService riskService;
    private final RiskRuntimeConfigService runtimeConfigService;
    private final PriceBandOrderSweeper priceBandOrderSweeper;

    public RiskController(
            RiskService riskService, RiskRuntimeConfigService runtimeConfigService) {
        this(riskService, runtimeConfigService, null);
    }

    @Autowired
    public RiskController(
            RiskService riskService,
            RiskRuntimeConfigService runtimeConfigService,
            @Autowired(required = false) PriceBandOrderSweeper priceBandOrderSweeper) {
        this.riskService = riskService;
        this.runtimeConfigService = runtimeConfigService;
        this.priceBandOrderSweeper = priceBandOrderSweeper;
    }

    @GetMapping(RiskApiPaths.RISK_BASE_PATH + "/account/latest")
    public RiskAccountSnapshotResponse latestAccountRisk(
            @RequestParam("userId") long userId,
            @RequestParam("accountType") String accountType,
            @RequestParam("settleAsset") String settleAsset) {
        try {
            return riskService.latestAccount(
                    RiskRequestBinding.userId(userId),
                    RiskRequestBinding.accountType(accountType),
                    RiskRequestBinding.asset(settleAsset));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @GetMapping(RiskApiPaths.RISK_BASE_PATH + "/positions/latest")
    public RiskPositionQueryResponse latestPositionRisk(@RequestParam("userId") long userId) {
        try {
            RiskRequestBinding.userId(userId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
        return riskService.latestPositions(userId);
    }

    /** 欧式期权与衍生品组合保证金（20 情景压力网格）实时评估接口，供 Web、移动端与管理后台查询。 */
    @GetMapping(RiskApiPaths.RISK_BASE_PATH + "/portfolio-margin")
    public Map<String, Object> portfolioMargin(@RequestParam("userId") long userId) {
        try {
            RiskRequestBinding.userId(userId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
        RiskPositionQueryResponse positions = riskService.latestPositions(userId);
        List<OptionPortfolioMarginCalculator.PortfolioLeg> legs =
                positions.positions().stream()
                        .filter(p -> p.signedQuantitySteps() != 0 && p.markPriceTicks() > 0)
                        .map(
                                p ->
                                        new OptionPortfolioMarginCalculator.PortfolioLeg(
                                                p.instrumentId(),
                                                false,
                                                null,
                                                (double) p.signedQuantitySteps(),
                                                (double) p.markPriceTicks(),
                                                0.0,
                                                0.0,
                                                0.60,
                                                (double) p.markPriceTicks(),
                                                Math.max(
                                                        p.positionMarginUnits(),
                                                        p.maintenanceMarginUnits()),
                                                p.maintenanceMarginUnits()))
                        .toList();
        var summary = OptionPortfolioMarginCalculator.evaluate(legs, 1.25, 1.0);
        return Map.of(
                "userId", userId,
                "positionCount", summary.positionCount(),
                "standaloneInitialMarginUnits", summary.standaloneInitialMarginUnits(),
                "standaloneMaintenanceMarginUnits", summary.standaloneMaintenanceMarginUnits(),
                "portfolioInitialMarginUnits", summary.portfolioInitialMarginUnits(),
                "portfolioMaintenanceMarginUnits", summary.portfolioMaintenanceMarginUnits(),
                "marginSavingsUnits", summary.marginSavingsUnits(),
                "worstScenarioLabel", summary.worstScenarioLabel(),
                "worstScenarioLossUnits", summary.worstScenarioLossUnits(),
                "computedAt", Instant.now().toString());
    }

    /** 管理端按需触发标记价偏离保护带自动清扫（保留 reduceOnly 减仓单）。 */
    @PostMapping(RiskApiPaths.RISK_BASE_PATH + "/admin/price-band-sweep")
    public Map<String, Object> priceBandSweep(
            @RequestHeader("X-Admin-User-Id") String adminUserId,
            @RequestBody PriceBandSweepRequest request) {
        requireAdmin(adminUserId);
        Guards.requireNonNull(request, "request is required");
        Guards.requireNonBlank(request.instrumentId(), "instrumentId is required");
        long mark = request.markPriceTicks() == null ? 0L : request.markPriceTicks();
        long bandBps =
                request.priceBandBps() == null
                        ? PriceBandOrderSweeper.DEFAULT_PRICE_BAND_BPS
                        : request.priceBandBps();
        int maxOrders = request.maxOrders() == null ? 200 : Math.min(1000, Math.max(1, request.maxOrders()));
        List<Long> swept =
                priceBandOrderSweeper == null
                        ? List.of()
                        : priceBandOrderSweeper.sweepInstrument(
                                request.instrumentId().trim(), mark, bandBps, maxOrders);
        return Map.of(
                "instrumentId", request.instrumentId().trim(),
                "markPriceTicks", mark,
                "priceBandBps", bandBps,
                "sweptCount", swept.size(),
                "sweptOrderIds", swept);
    }

    public record PriceBandSweepRequest(
            String instrumentId, Long markPriceTicks, Long priceBandBps, Integer maxOrders) {}

    @GetMapping(RiskApiPaths.RISK_BASE_PATH + "/liquidation-candidates")
    public LiquidationCandidateQueryResponse liquidationCandidates(
            @RequestParam(value = "status", defaultValue = "NEW") String status,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        try {
            return riskService.liquidationCandidates(
                    RiskRequestBinding.candidates(status, limit, null, null));
        } catch (ReadViewUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping(RiskApiPaths.RISK_BASE_PATH + "/admin/runtime-config")
    public Map<String, Object> runtimeConfig(@RequestHeader("X-Admin-User-Id") String adminUserId) {
        requireAdmin(adminUserId);
        return runtimeConfigService.current();
    }

    @PostMapping(RiskApiPaths.RISK_BASE_PATH + "/admin/runtime-config")
    public Map<String, Object> updateRuntimeConfig(
            @RequestHeader("X-Admin-User-Id") String adminUserId,
            @RequestBody RuntimeConfigUpdate request) {
        try {
            Guards.requireNonNull(request, "request is required");
            return runtimeConfigService.update(
                    requireAdmin(adminUserId),
                    RiskRequestBinding.command(
                            new RiskRuleUpdateCommand(
                                    request.expectedVersion(),
                                    null,
                                    request.calculationEnabled(),
                                    request.scanDelayMs(),
                                    request.scanBatchSize(),
                                    request.reason())));
        } catch (RiskScanControlConflictException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public record RuntimeConfigUpdate(
            Long expectedVersion,
            Boolean calculationEnabled,
            Long scanDelayMs,
            Integer scanBatchSize,
            String reason) {}

    private static String requireAdmin(String adminUserId) {
        Guards.requireNonBlank(adminUserId, "admin user header is required");
        return adminUserId.trim();
    }
}
