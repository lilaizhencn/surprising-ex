package com.surprising.liquidation.provider.controller;

import com.surprising.trading.api.utils.Guards;
import com.surprising.liquidation.api.model.LiquidationOrderQueryResponse;
import com.surprising.liquidation.provider.service.LiquidationService;
import org.springframework.http.HttpStatus;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/admin/liquidations")
public class AdminLiquidationController {

    private final LiquidationService liquidationService;

    public AdminLiquidationController(LiquidationService liquidationService) {
        this.liquidationService = liquidationService;
    }

    @GetMapping("/orders")
    public LiquidationOrderQueryResponse orders(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "limit", defaultValue = "100") int limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "sort", required = false) String sort) {
        requireAdmin(adminUserId);
        try {
            return liquidationService.orders(userId, limit, cursor, sort);
        } catch (ReadViewUnavailableException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @PostMapping("/run-cycle")
    public LiquidationService.WorkCycle runCycle(
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId) {
        requireAdmin(adminUserId);
        return liquidationService.processWork();
    }

    private void requireAdmin(String adminUserId) {
        if (Guards.isBlank(adminUserId)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "admin identity header is required");
        }
    }
}
