package com.surprising.gateway.provider.service;

import com.surprising.account.api.model.AccountApiModels.BalanceResponse;
import com.surprising.account.provider.service.AccountService;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.exception.OrderCommandRejectedException;
import com.surprising.trading.order.model.OrderDomainModels.ActiveOrderPageQuery;
import com.surprising.trading.order.service.OrderQueryService;
import com.surprising.trading.order.service.OrderService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OpenTradingApiService {
    private final GatewayProperties properties;
    private final OrderService orderService;
    private final OrderQueryService orderQueries;
    private final AccountService accountService;
    private final ComplianceService complianceService;
    private final OpenApiSupport support;

    public OpenTradingApiService(
            GatewayProperties properties,
            @Autowired(required = false) OrderService orderService,
            @Autowired(required = false) OrderQueryService orderQueries,
            @Autowired(required = false) AccountService accountService,
            ComplianceService complianceService,
            OpenApiSupport support) {
        this.properties = properties;
        this.orderService = orderService;
        this.orderQueries = orderQueries;
        this.accountService = accountService;
        this.complianceService = complianceService;
        this.support = support;
    }

    public ResponseEntity<byte[]> account(HttpServletRequest request, byte[] body) {
        long userId = support.authenticate(request, "READ", body);
        var balanceResp = accountService.balances(userId);
        boolean walletEnabled = properties.getCustodyWallet().isEnabled();
        List<Map<String, Object>> balances =
                balanceResp.balances() == null
                        ? List.of()
                        : balanceResp.balances().stream().map(this::balanceView).toList();
        return support.json(
                HttpStatus.OK,
                Map.of(
                        "makerCommission",
                        0,
                        "takerCommission",
                        0,
                        "buyerCommission",
                        0,
                        "sellerCommission",
                        0,
                        "canTrade",
                        true,
                        "canWithdraw",
                        walletEnabled && support.isKycVerified(complianceService.kyc(userId)),
                        "canDeposit",
                        walletEnabled,
                        "updateTime",
                        System.currentTimeMillis(),
                        "accountType",
                        "SPOT",
                        "balances",
                        balances));
    }

    private Map<String, Object> balanceView(BalanceResponse b) {
        int scale = properties.getBinanceApi().scale(b.asset()).getQuantityScale();
        return Map.of(
                "asset",
                b.asset(),
                "free",
                support.decimalString(b.availableUnits(), scale),
                "locked",
                support.decimalString(b.lockedUnits(), scale));
    }

    public ResponseEntity<byte[]> accountStatus(HttpServletRequest request) {
        support.authenticate(request, "READ");
        return support.json(HttpStatus.OK, Map.of("data", "Normal"));
    }

    public ResponseEntity<byte[]> openOrders(HttpServletRequest request, byte[] body) {
        long userId = support.authenticate(request, "READ", body);
        String symbol = request.getParameter("symbol");
        ProductLine line = support.productLine(request);
        var resp =
                orderQueries.openOrders(
                        userId,
                        optionalInstrumentId(symbol, line),
                        new ActiveOrderPageQuery(support.capped(request.getParameter("limit")), 0L),
                        null);
        return support.json(HttpStatus.OK, orderViews(resp.orders(), symbol, line));
    }

    public ResponseEntity<byte[]> historyOrders(HttpServletRequest request, byte[] body) {
        long userId = support.authenticate(request, "READ", body);
        String symbol = request.getParameter("symbol");
        ProductLine line = support.productLine(request);
        var resp =
                orderQueries.historyOrders(
                        userId,
                        optionalInstrumentId(symbol, line),
                        support.capped(request.getParameter("limit")),
                        support.longParameter(request, "orderId"),
                        support.longParameter(request, "startTime"),
                        support.longParameter(request, "endTime"),
                        null,
                        null,
                        null);
        List<OrderResponse> sorted =
                resp.orders() == null
                        ? List.of()
                        : resp.orders().stream()
                                .sorted(Comparator.comparingLong(OrderResponse::orderId))
                                .toList();
        return support.json(HttpStatus.OK, orderViews(sorted, symbol, line));
    }

    private String optionalInstrumentId(String symbol, ProductLine line) {
        return Guards.hasText(symbol)
                ? properties.getBinanceApi().backendInstrumentId(symbol, line)
                : null;
    }

    private List<Map<String, Object>> orderViews(
            List<OrderResponse> orders, String symbol, ProductLine line) {
        if (orders == null) return List.of();
        return orders.stream()
                .map(ord -> {
                    String rowSymbol =
                            (Guards.isBlank(symbol))
                                    ? properties
                                            .getBinanceApi()
                                            .externalSymbol(ord.instrumentId(), line)
                                    : symbol;
                    return orderView(ord, rowSymbol, properties.getBinanceApi().scale(rowSymbol));
                })
                .toList();
    }

    public ResponseEntity<byte[]> order(HttpServletRequest request, byte[] body) {
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        Map<String, Object> params = support.parameters(request, body);
        long userId = support.authenticate(request, "GET".equals(method) ? "READ" : "TRADE", body);
        String symbol = support.required(params, "symbol");
        String instrumentId =
                properties
                        .getBinanceApi()
                        .backendInstrumentId(symbol, support.productLine(request));
        return switch (method) {
            case "POST" -> placeOrder(params, userId, symbol, instrumentId);
            case "DELETE" -> cancelOrder(params, userId, symbol);
            default -> queryOrder(params, userId, symbol);
        };
    }

    private ResponseEntity<byte[]> placeOrder(
            Map<String, Object> params, long userId, String symbol, String instrumentId) {
        var scale = properties.getBinanceApi().scale(symbol);
        String type = support.required(params, "type").toUpperCase(Locale.ROOT);
        String rawTif = support.first(params, "timeInForce");
        String tif =
                rawTif == null
                        ? ("MARKET".equals(type) ? "IOC" : "GTC")
                        : rawTif.toUpperCase(Locale.ROOT);
        long priceTicks =
                "MARKET".equals(type)
                        ? 0L
                        : support.decimalUnits(
                                support.required(params, "price"), scale.getPriceScale());
        var req =
                new PlaceOrderRequest(
                        userId,
                        support.first(params, "newClientOrderId", "clientOrderId"),
                        instrumentId,
                        OrderSide.valueOf(
                                support.required(params, "side").toUpperCase(Locale.ROOT)),
                        OrderType.valueOf(type),
                        TimeInForce.valueOf("GTX".equals(tif) ? "GTC" : tif),
                        priceTicks,
                        support.decimalUnits(
                                support.required(params, "quantity"), scale.getQuantityScale()),
                        MarginMode.CROSS,
                        PositionSide.NET,
                        support.booleanValue(params.get("reduceOnly")),
                        "GTX".equals(tif));
        return executeCommand(() -> orderService.placeCommand(req), symbol, scale);
    }

    private ResponseEntity<byte[]> cancelOrder(
            Map<String, Object> params, long userId, String symbol) {
        Long orderId = support.longParameter(params, "orderId");
        return executeCommand(
                () -> orderService.cancelCommand(new CancelOrderRequest(userId, orderId)),
                symbol,
                properties.getBinanceApi().scale(symbol));
    }

    private ResponseEntity<byte[]> executeCommand(
            Supplier<OrderCommandReceipt> action,
            String symbol,
            GatewayProperties.SymbolScale scale) {
        OrderCommandReceipt receipt;
        try {
            receipt = action.get();
        } catch (ResponseStatusException | IllegalArgumentException ex) {
            throw ex;
        } catch (OrderCommandRejectedException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage(), ex);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, ex.getMessage(), ex);
        }
        if (receipt != null && receipt.result() instanceof OrderResponse resp)
            return support.json(HttpStatus.OK, orderView(resp, symbol, scale));
        throw nonCommittedOrderException(receipt);
    }

    private ResponseEntity<byte[]> queryOrder(
            Map<String, Object> params, long userId, String symbol) {
        String orderId = support.first(params, "orderId");
        String clientOrderId = support.first(params, "origClientOrderId", "clientOrderId");
        var scale = properties.getBinanceApi().scale(symbol);
        if (orderId != null)
            return support.json(
                    HttpStatus.OK,
                    orderView(
                            orderQueries.get(userId, Long.parseLong(orderId), null),
                            symbol,
                            scale));
        if (clientOrderId != null)
            return support.json(
                    HttpStatus.OK,
                    orderView(
                            orderQueries.getByClientOrderId(userId, clientOrderId, null),
                            symbol,
                            scale));
        throw new IllegalArgumentException("orderId or origClientOrderId is required");
    }

    private ResponseStatusException nonCommittedOrderException(OrderCommandReceipt receipt) {
        if (receipt == null)
            return new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "order command returned no receipt");
        HttpStatus status =
                switch (receipt.code()) {
                    case "IDEMPOTENCY_CONFLICT" -> HttpStatus.CONFLICT;
                    case "CLIENT_BACKPRESSURED" -> HttpStatus.TOO_MANY_REQUESTS;
                    case "MATCHING_PENDING", "RESULT_UNKNOWN" -> HttpStatus.ACCEPTED;
                    case "RESULT_UNKNOWN_OUTSIDE_RETENTION" -> HttpStatus.GONE;
                    default -> HttpStatus.SERVICE_UNAVAILABLE;
                };
        String reason =
                Guards.hasText(receipt.message())
                        ? receipt.code() + ": " + receipt.message()
                        : receipt.code();
        return new ResponseStatusException(status, reason);
    }

    private Map<String, Object> orderView(
            OrderResponse o, String requestedSymbol, GatewayProperties.SymbolScale scale) {
        String symbol =
                (Guards.isBlank(requestedSymbol))
                        ? properties
                                .getBinanceApi()
                                .externalSymbol(o.instrumentId(), ProductLine.SPOT)
                        : requestedSymbol;
        long ts = o.createdAt() != null ? o.createdAt().toEpochMilli() : System.currentTimeMillis();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("symbol", symbol);
        r.put("orderId", o.orderId());
        r.put("orderListId", -1);
        r.put("clientOrderId", o.clientOrderId());
        r.put("transactTime", ts);
        r.put("price", support.decimalString(o.priceTicks(), scale.getPriceScale()));
        r.put("origQty", support.decimalString(o.quantitySteps(), scale.getQuantityScale()));
        r.put(
                "executedQty",
                support.decimalString(o.executedQuantitySteps(), scale.getQuantityScale()));
        r.put("cummulativeQuoteQty", "0");
        r.put("status", mapStatus(o.status() != null ? o.status().name() : "NEW"));
        r.put("timeInForce", o.timeInForce() != null ? o.timeInForce().name() : "GTC");
        r.put("type", o.orderType() != null ? o.orderType().name() : "LIMIT");
        r.put("side", o.side() != null ? o.side().name() : "BUY");
        r.put("workingTime", ts);
        r.put("selfTradePreventionMode", "NONE");
        return r;
    }

    private static String mapStatus(String value) {
        return switch (value) {
            case "FILLED", "PARTIALLY_FILLED", "REJECTED" -> value;
            case "CANCELED", "CANCEL_REQUESTED" -> "CANCELED";
            default -> "NEW";
        };
    }
}
