package com.surprising.liquidation.provider.controller;

import com.surprising.derivatives.lifecycle.support.LifecycleConfigUpdate;
import com.surprising.liquidation.api.LiquidationApiPaths;
import com.surprising.liquidation.api.model.LiquidationModels.LiquidationOrderQueryResponse;
import com.surprising.liquidation.provider.service.*;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequiredArgsConstructor
public class LiquidationController {
    private final LiquidationService liquidationService;
    private final LiquidationRuntimeConfigService runtimeConfigService;

    @GetMapping(LiquidationApiPaths.BASE_PATH + "/orders")
    public LiquidationOrderQueryResponse orders(
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        try {
            return liquidationService.orders(userId, limit);
        } catch (ReadViewUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping(LiquidationApiPaths.BASE_PATH + "/orders/by-candidate")
    public LiquidationOrderQueryResponse ordersByCandidate(
            @RequestParam("candidateId") long candidateId) {
        try {
            return liquidationService.ordersByCandidate(candidateId);
        } catch (ReadViewUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping(LiquidationApiPaths.BASE_PATH + "/admin/runtime-config")
    public Map<String, Object> runtimeConfig(@RequestHeader("X-Admin-User-Id") String adminUserId) {
        return runtimeConfigService.current();
    }

    @PostMapping(LiquidationApiPaths.BASE_PATH + "/admin/runtime-config")
    public Map<String, Object> updateRuntimeConfig(
            @RequestHeader("X-Admin-User-Id") String admin,
            @RequestBody RuntimeConfigUpdate request) {
        try {
            LifecycleConfigUpdate.validate(admin, request);
            return runtimeConfigService.update(
                    admin,
                    request.expectedVersion(),
                    request.executionEnabled(),
                    request.liquidationFeeRatePpm(),
                    request.delayMs(),
                    request.workBatchSize(),
                    request.maxPagesPerRun(),
                    request.maxWorkBytes(),
                    request.bookAuctionEnabled(),
                    request.bookAuctionPriceBandBps(),
                    request.takeoverAccountUserId(),
                    request.reason().trim());
        } catch (org.springframework.dao.OptimisticLockingFailureException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    public record RuntimeConfigUpdate(
            Long expectedVersion,
            Boolean executionEnabled,
            Long liquidationFeeRatePpm,
            Long delayMs,
            Integer workBatchSize,
            Integer maxPagesPerRun,
            Integer maxWorkBytes,
            Boolean bookAuctionEnabled,
            Long bookAuctionPriceBandBps,
            Long takeoverAccountUserId,
            String reason)
            implements LifecycleConfigUpdate {}
}
