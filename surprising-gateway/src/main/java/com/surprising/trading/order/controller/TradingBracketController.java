package com.surprising.trading.order.controller;

import com.surprising.gateway.provider.product.GatewayUserIdentity;
import com.surprising.trading.api.model.TradingApiModels.TriggerPriceSource;
import com.surprising.trading.order.service.BracketOrderDispatcher;
import com.surprising.trading.order.service.BracketOrderDispatcher.PendingBracketView;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 未成交委托绑定的止盈止损（Bracket TP/SL）查询、修改与取消接口。 */
@RestController
public class TradingBracketController {
    private final BracketOrderDispatcher bracketOrderDispatcher;

    public TradingBracketController(BracketOrderDispatcher bracketOrderDispatcher) {
        this.bracketOrderDispatcher = bracketOrderDispatcher;
    }

    public record UpdateOrderBracketRequest(
            long takeProfitPriceTicks,
            long stopLossPriceTicks,
            TriggerPriceSource tpSlPriceSource) {}

    @GetMapping("/api/v1/trading/orders/brackets")
    public List<PendingBracketView> list(
            @RequestParam(value = "userId", required = false) Long queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @RequestParam(value = "instrumentId", required = false) String instrumentId) {
        long userId = GatewayUserIdentity.requireUserId(queryUserId, headerUserId, adminUserId);
        return TradingControllerSupport.call(
                () -> bracketOrderDispatcher.listPendingBrackets(userId, instrumentId));
    }

    @PutMapping("/api/v1/trading/orders/{orderId}/bracket")
    public ResponseEntity<PendingBracketView> upsert(
            @RequestParam(value = "userId", required = false) Long queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @PathVariable("orderId") long orderId,
            @RequestBody UpdateOrderBracketRequest request) {
        long userId = GatewayUserIdentity.requireUserId(queryUserId, headerUserId, adminUserId);
        return TradingControllerSupport.call(
                () -> {
                    PendingBracketView updated =
                            bracketOrderDispatcher.upsertBracket(
                                    userId,
                                    orderId,
                                    request == null ? 0L : request.takeProfitPriceTicks(),
                                    request == null ? 0L : request.stopLossPriceTicks(),
                                    request == null ? null : request.tpSlPriceSource());
                    return updated == null
                            ? ResponseEntity.noContent().build()
                            : ResponseEntity.ok(updated);
                });
    }

    @DeleteMapping("/api/v1/trading/orders/{orderId}/bracket")
    public ResponseEntity<Void> delete(
            @RequestParam(value = "userId", required = false) Long queryUserId,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId,
            @RequestHeader(value = "X-Admin-User-Id", required = false) String adminUserId,
            @PathVariable("orderId") long orderId) {
        long userId = GatewayUserIdentity.requireUserId(queryUserId, headerUserId, adminUserId);
        return TradingControllerSupport.call(
                () -> {
                    bracketOrderDispatcher.deleteBracket(userId, orderId);
                    return ResponseEntity.noContent().build();
                });
    }
}
