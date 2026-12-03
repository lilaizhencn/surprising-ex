package com.surprising.trading.api.client;

import com.surprising.trading.api.model.TradingApiModels.OrderBookSnapshotResponse;
import jakarta.validation.constraints.*;
import org.springframework.web.bind.annotation.*;

public interface MarketDataRpcApi {
    @GetMapping("/api/v1/trading/market/orderbook")
    OrderBookSnapshotResponse orderBook(@RequestParam("instrumentId") @NotBlank String instrumentId,
                                        @RequestParam(value = "depth", defaultValue = "30")
                                        @Min(1) @Max(100) int depth);
}
