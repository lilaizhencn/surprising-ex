package com.surprising.trading.order.controller;

import com.surprising.gateway.provider.auth.model.OperatingUser;
import com.surprising.trading.order.model.GridStrategyModels.*;
import com.surprising.trading.order.service.GridStrategyService;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/trading/grid")
public class GridStrategyController {
    private final GridStrategyService gridStrategyService;

    public GridStrategyController(GridStrategyService gridStrategyService) {
        this.gridStrategyService = gridStrategyService;
    }

    @PostMapping("/create")
    public GridStrategyRecord create(
            @OperatingUser long userId,
            @Valid @RequestBody CreateGridStrategyRequest request,
            @RequestParam(defaultValue = "0") long currentPriceTicks) {
        try {
            return gridStrategyService.createAndStartGrid(userId, request, currentPriceTicks);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping("/list")
    public List<GridStrategyRecord> list(@OperatingUser long userId) {
        return gridStrategyService.listStrategies(userId);
    }

    @GetMapping("/{strategyId}")
    public GridStrategyDetailResponse detail(
            @OperatingUser long userId, @PathVariable long strategyId) {
        try {
            return gridStrategyService.getDetail(userId, strategyId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @PostMapping("/{strategyId}/stop")
    public GridStrategyRecord stop(@OperatingUser long userId, @PathVariable long strategyId) {
        try {
            return gridStrategyService.stopGrid(userId, strategyId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        }
    }

    @PostMapping("/{strategyId}/pause")
    public GridStrategyRecord pause(@OperatingUser long userId, @PathVariable long strategyId) {
        try {
            return gridStrategyService.pauseGrid(userId, strategyId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        }
    }

    @PostMapping("/{strategyId}/resume")
    public GridStrategyRecord resume(
            @OperatingUser long userId,
            @PathVariable long strategyId,
            @RequestParam(defaultValue = "0") long currentPriceTicks) {
        try {
            return gridStrategyService.resumeGrid(userId, strategyId, currentPriceTicks);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        }
    }

    @DeleteMapping("/{strategyId}")
    public void delete(@OperatingUser long userId, @PathVariable long strategyId) {
        try {
            gridStrategyService.deleteGrid(userId, strategyId);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, ex.getMessage(), ex);
        } catch (IllegalStateException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        }
    }
}
