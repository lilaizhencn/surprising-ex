package com.surprising.candlestick.provider.controller;

import com.surprising.candlestick.api.CandlestickApiPaths;
import com.surprising.candlestick.api.model.CandlestickApiModels.*;
import com.surprising.candlestick.provider.service.*;
import com.surprising.gateway.provider.support.MarketDataBinaryCodec;
import jakarta.validation.Valid;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Validated
@RestController
@RequiredArgsConstructor
public class CandlestickController {
    private final CandleQueryService candleQueryService;
    private final RecentTradeQueryService recentTradeQueryService;
    private final com.surprising.candlestick.provider.config.CandlestickProperties properties;

    @GetMapping(
            value = CandlestickApiPaths.BASE_PATH + "/trades/recent",
            produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> recentTrades(
            @RequestParam("instrumentId") String instrumentId,
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @RequestHeader(value = "X-Product-Line", required = false) String productLine) {
        if (productLine != null
                && !properties.getProductLine().name().equalsIgnoreCase(productLine))
            throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND, "product line is not enabled here");
        try {
            byte[] binary =
                    MarketDataBinaryCodec.encodeRecentTrades(
                            recentTradeQueryService.recent(instrumentId, limit));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(binary);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping(
            value = CandlestickApiPaths.BASE_PATH + "/candles",
            produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> queryCandles(
            @RequestParam("instrumentId") String instrumentId,
            @RequestParam("period") String period,
            @RequestParam("startTime") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Valid
                    Instant startTime,
            @RequestParam("endTime") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Valid
                    Instant endTime,
            @RequestParam(value = "limit", defaultValue = "500") int limit) {
        try {
            CandleQueryResponse res =
                    candleQueryService.query(instrumentId, period, startTime, endTime, limit);
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(MarketDataBinaryCodec.encodeCandlesResponse(res));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    @GetMapping(
            value = CandlestickApiPaths.BASE_PATH + "/candles/latest",
            produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<byte[]> latestCandle(
            @RequestParam("instrumentId") String instrumentId,
            @RequestParam("period") String period) {
        try {
            CandleResponse latest =
                    candleQueryService
                            .latest(instrumentId, period)
                            .orElseThrow(() ->
                                    new ResponseStatusException(
                                            HttpStatus.NOT_FOUND, "candle not found"));
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(MarketDataBinaryCodec.encodeSingleCandle(latest));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage(), ex);
        }
    }
}
