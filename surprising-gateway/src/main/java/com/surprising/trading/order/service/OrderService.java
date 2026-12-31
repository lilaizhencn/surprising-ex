package com.surprising.trading.order.service;

import static com.surprising.trading.order.service.OrderCoreMapper.*;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.matching.service.MatchingMarketDataService;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.*;
import com.surprising.trading.order.model.OrderDomainModels.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final TradingOrderProperties properties;
    private final OrderValidator orderValidator;
    private final OrderAeronGateway aeron;
    private final MatchingMarketDataService bboOrderBook;
    private final BracketOrderDispatcher bracketOrderDispatcher;

    public OrderService(
            TradingOrderProperties properties,
            OrderValidator orderValidator,
            OrderAeronGateway aeron,
            MatchingMarketDataService bboOrderBook,
            @Autowired(required = false) BracketOrderDispatcher bracketOrderDispatcher) {
        this.properties = properties;
        this.orderValidator = orderValidator;
        this.aeron = aeron;
        this.bboOrderBook = bboOrderBook;
        this.bracketOrderDispatcher = bracketOrderDispatcher;
    }

    public OrderResponse place(PlaceOrderRequest request) {
        requireAeron();
        PlaceOrderRequest prepared = prepareOrder(request);
        OrderResponse response = submitPlaceOrder(prepared);
        if (bracketOrderDispatcher != null && prepared.hasBracketOrders() && response != null) {
            bracketOrderDispatcher.registerBracket(prepared, response);
        }
        return response;
    }

    OrderResponse placeAlgoChild(PlaceOrderRequest request) {
        requireAeron();
        return submitPlaceOrder(prepareOrder(request, true));
    }

    public OrderCommandReceipt placeCommand(PlaceOrderRequest request) {
        requireAeron();
        PlaceOrderRequest prepared = prepareOrder(request);
        return registerBracket(prepared, receipt(submitPlaceCommand(prepared)));
    }

    public CompletionStage<OrderCommandReceipt> placeCommandAsync(PlaceOrderRequest request) {
        requireAeron();
        PlaceOrderRequest prepared = prepareOrder(request);
        return submitPlaceCommandAsync(prepared)
                .thenApply(execution -> registerBracket(prepared, receipt(execution)));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OrderExpirationScheduler expirationScheduler;

    private OrderCommandReceipt registerBracket(
            PlaceOrderRequest prepared, OrderCommandReceipt receipt) {
        if (receipt != null && receipt.result() instanceof OrderResponse order) {
            if (bracketOrderDispatcher != null && prepared.hasBracketOrders()) {
                bracketOrderDispatcher.registerBracket(prepared, order);
            }
            if (expirationScheduler != null && prepared.expireTimeEpochMs() != null) {
                expirationScheduler.register(
                        order.userId(), order.orderId(), prepared.expireTimeEpochMs());
            }
        }
        return receipt;
    }

    OrderResponse submitPlaceOrder(PlaceOrderRequest request) {
        CommandExecution execution = submitPlaceCommand(request);
        return requireOrder(
                commandOrder(
                        terminalResponse(execution), execution.prospectiveOrderIds().getFirst()),
                "placed order missing");
    }

    CommandExecution submitPlaceCommand(PlaceOrderRequest request) {
        return submit(preparePlace(request));
    }

    CompletionStage<CommandExecution> submitPlaceCommandAsync(PlaceOrderRequest request) {
        return submitAsync(preparePlace(request));
    }

    private PreparedCommand preparePlace(PlaceOrderRequest request) {
        String clientOrderId = requireClientKey(request.clientOrderId(), "clientOrderId");
        ProductLine productLine = configuredProductLine();
        long orderId = StableOrderIdentity.orderId(productLine, request.userId(), clientOrderId);
        return new PreparedCommand(
                CoreMessageType.PLACE_ORDER,
                StableOrderIdentity.commandId(productLine, request.userId(), clientOrderId),
                request.userId(),
                TradingCommandCodec.encodePlaceOrder(buildPlaceCommand(orderId, request)),
                List.of(orderId),
                CommandKind.PLACE);
    }

    CommandExecution submit(PreparedCommand command) {
        CoreCommandOutcome outcome =
                requireAeron()
                        .commandOutcome(
                                command.type(),
                                command.commandId(),
                                command.userId(),
                                command.payload());
        return new CommandExecution(
                command.commandId(), command.orderIds(), outcome, command.kind());
    }

    CompletionStage<CommandExecution> submitAsync(PreparedCommand command) {
        return requireAeron()
                .commandOutcomeAsync(
                        command.type(), command.commandId(), command.userId(), command.payload())
                .thenApply(outcome ->
                        new CommandExecution(
                                command.commandId(), command.orderIds(), outcome, command.kind()));
    }

    PlaceOrderRequest prepareOrder(PlaceOrderRequest request) {
        return prepareOrder(request, false);
    }

    private PlaceOrderRequest prepareOrder(PlaceOrderRequest request, boolean algoChild) {
        PlaceOrderRequest normalized = normalize(request);
        Guards.rejectIf(
                normalized.clientOrderId().startsWith("algo-") != algoChild,
                "clientOrderId uses the reserved algo child namespace");
        if (orderValidator != null) {
            InstrumentRule instrument =
                    orderValidator.currentRule(normalized.instrumentId()).orElse(null);
            ValidationResult validation =
                    instrument == null
                            ? orderValidator.validate(normalized)
                            : orderValidator.validate(normalized, instrument);
            Guards.rejectIf(!validation.accepted(), () -> validation.rejectReason());
        }
        if (normalized.hasBracketOrders()) {
            validateBracketPlacementState(normalized);
        }
        validateOpenOrderLimit(normalized);
        return normalized;
    }

    private void validateOpenOrderLimit(PlaceOrderRequest request) {
        if (aeron == null || request.reduceOnly()) {
            return;
        }
        int maxOpenOrders =
                properties != null && properties.getRisk() != null
                        ? properties.getRisk().getMaxOpenOrdersPerUser()
                        : 20;
        if (maxOpenOrders <= 0) {
            return;
        }
        List<CoreOrderStateView> openOrders =
                aeron.openOrders(request.userId(), "", 0L, maxOpenOrders);
        if (openOrders != null && openOrders.size() >= maxOpenOrders) {
            throw new IllegalStateException(
                    "OPEN_ORDER_LIMIT_EXCEEDED: at most "
                            + maxOpenOrders
                            + " open orders are allowed per product line");
        }
    }

    private void validateBracketPlacementState(PlaceOrderRequest request) {
        ProductLine productLine = configuredProductLine();
        if (productLine == null || !productLine.isDerivative()) {
            return;
        }
        if (aeron != null) {
            CoreUserStateView state = aeron.userState(request.userId());
            if (state != null && state.positionMode() == CorePositionMode.ONE_WAY) {
                MarginMode normalizedMode = MarginMode.defaultIfNull(request.marginMode());
                PositionSide normalizedSide = PositionSide.defaultIfNull(request.positionSide());
                for (CorePositionView position : state.positions()) {
                    if (!position.instrumentId().equalsIgnoreCase(request.instrumentId())
                            || !position.marginMode().name().equals(normalizedMode.name())
                            || !position.positionSide().name().equals(normalizedSide.name())
                            || position.signedQuantitySteps() == 0) {
                        continue;
                    }
                    long existingQty = position.signedQuantitySteps();
                    boolean opposite =
                            (existingQty > 0 && request.side() == OrderSide.SELL)
                                    || (existingQty < 0 && request.side() == OrderSide.BUY);
                    if (opposite && request.quantitySteps() <= Math.absExact(existingQty)) {
                        throw new IllegalArgumentException(
                                "bracket orders cannot be set on an order that reduces an existing"
                                        + " opposite position");
                    }
                }
            }
        }
        if (bracketOrderDispatcher != null) {
            bracketOrderDispatcher.validateBracketTierCapacity(request);
        }
    }

    public TestOrderResponse test(PlaceOrderRequest request) {
        PlaceOrderRequest normalized = normalize(request);
        ValidationResult validation = orderValidator.validate(normalized);
        if (!validation.accepted()) {
            return testRejected(validation, "ORDER_RULES");
        }
        return dryRunOpeningFunds(normalized, validation);
    }

    public OrderAeronGateway.PreflightResult preflight(PlaceOrderRequest request) {
        ProductLine productLine = configuredProductLine();
        long orderId =
                StableOrderIdentity.orderId(
                        productLine,
                        request.userId(),
                        requireClientKey(request.clientOrderId(), "clientOrderId"));
        return requireAeron().preflight(request.userId(), buildPlaceCommand(orderId, request));
    }

    public AmendOrderResponse replace(OrderResponse original, PlaceOrderRequest replacement) {
        String clientOrderId = requireClientKey(replacement.clientOrderId(), "clientOrderId");
        ProductLine productLine = configuredProductLine();
        long replacementOrderId =
                StableOrderIdentity.replacementOrderId(
                        productLine, replacement.userId(), clientOrderId);
        PlaceOrderCommand replacementCommand = buildPlaceCommand(replacementOrderId, replacement);
        UUID commandId =
                StableOrderIdentity.replacementCommandId(
                        productLine, replacement.userId(), clientOrderId);
        var response =
                requireAeron()
                        .commandOutcome(
                                CoreMessageType.REPLACE_ORDER,
                                commandId,
                                replacement.userId(),
                                TradingCommandCodec.encodeReplaceOrder(
                                        new ReplaceOrderCommand(
                                                original.orderId(), replacementCommand)));
        return toAmendResponse(
                terminalResponse(
                        new CommandExecution(
                                commandId,
                                List.of(original.orderId(), replacementOrderId),
                                response,
                                CommandKind.REPLACE)),
                original.orderId(),
                replacementOrderId,
                "replaced original order missing",
                "replacement order missing",
                "order replaced");
    }

    public AmendOrderResponse amend(AmendOrderRequest request) {
        requireAeron();
        AmendOrderRequest normalized = OrderRequestNormalizer.normalizeAmend(request);
        CommandExecution execution = submitReplaceCommand(normalized);
        return toAmendResponse(
                terminalResponse(execution),
                normalized.orderId(),
                execution.prospectiveOrderIds().getLast(),
                "amended original order missing",
                "amended replacement order missing",
                "order amended");
    }

    private AmendOrderResponse toAmendResponse(
            CoreResponse responseValue,
            long originalId,
            long replacementId,
            String missingOriginal,
            String missingReplacement,
            String okMessage) {
        CoreCommandResultView result = requireCommandResult(responseValue);
        CoreOrderStateView canceledView =
                result.orders().stream()
                        .filter(value -> value.orderId() == originalId)
                        .findFirst()
                        .orElse(null);
        CoreOrderStateView placedView =
                result.orders().stream()
                        .filter(value -> value.orderId() == replacementId)
                        .findFirst()
                        .orElse(null);
        if (bracketOrderDispatcher != null) {
            bracketOrderDispatcher.migrateBracket(originalId, replacementId, placedView);
        }
        return new AmendOrderResponse(
                requireOrder(canceledView, missingOriginal),
                requireOrder(placedView, missingReplacement),
                true,
                placedView.status().equals("REJECTED") ? "replacement rejected" : okMessage);
    }

    public OrderCommandReceipt amendCommand(AmendOrderRequest request) {
        requireAeron();
        return receipt(submitReplaceCommand(OrderRequestNormalizer.normalizeAmend(request)));
    }

    public CompletionStage<OrderCommandReceipt> amendCommandAsync(AmendOrderRequest request) {
        requireAeron();
        return submitReplaceCommandAsync(OrderRequestNormalizer.normalizeAmend(request))
                .thenApply(this::receipt);
    }

    CommandExecution submitReplaceCommand(AmendOrderRequest request) {
        return submit(prepareAmend(request));
    }

    CompletionStage<CommandExecution> submitReplaceCommandAsync(AmendOrderRequest request) {
        return submitAsync(prepareAmend(request));
    }

    private PreparedCommand prepareAmend(AmendOrderRequest request) {
        String clientOrderId = requireClientKey(request.newClientOrderId(), "newClientOrderId");
        String clientRequestId = requireClientKey(request.clientRequestId(), "clientRequestId");
        ProductLine productLine = configuredProductLine();
        long replacementOrderId =
                StableOrderIdentity.replacementOrderId(
                        productLine, request.userId(), clientOrderId);
        AmendOrderCommand command =
                new AmendOrderCommand(
                        request.orderId(),
                        replacementOrderId,
                        clientOrderId,
                        request.priceTicks(),
                        request.quantitySteps(),
                        request.timeInForce() == null ? null : timeInForce(request.timeInForce()),
                        request.postOnly());
        return new PreparedCommand(
                CoreMessageType.AMEND_ORDER,
                StableOrderIdentity.replacementCommandId(
                        productLine, request.userId(), clientRequestId),
                request.userId(),
                TradingCommandCodec.encodeAmendOrder(command),
                List.of(request.orderId(), replacementOrderId),
                CommandKind.AMEND);
    }

    public OrderResponse closePosition(ClosePositionRequest request) {
        Guards.requireNonNull(request, "close position request is required");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        String clientOrderId =
                OrderRequestNormalizer.normalizeClientOrderId(request.clientOrderId());
        String instrumentId = OrderRequestNormalizer.normalizeInstrumentId(request.instrumentId());
        MarginMode marginMode = MarginMode.defaultIfNull(request.marginMode());
        PositionSide positionSide = PositionSide.defaultIfNull(request.positionSide());
        ProductLine productLine = currentProductLine();
        long quantity =
                requireClosePosition(
                        productLine, request.userId(), instrumentId, marginMode, positionSide);
        Guards.rejectStateIf(quantity == 0L, "open position not found");
        OrderSide closeSide = quantity > 0L ? OrderSide.SELL : OrderSide.BUY;
        // 一键平仓前先撤销同仓位未成交的 reduceOnly 平仓限价单，避免触发 REDUCE_ONLY_CAPACITY_EXCEEDED
        boolean canceledReduceOnly =
                cancelConflictingReduceOnlyOrders(
                        request.userId(), instrumentId, marginMode, positionSide, closeSide);
        if (canceledReduceOnly) {
            quantity =
                    requireClosePosition(
                            productLine, request.userId(), instrumentId, marginMode, positionSide);
            Guards.rejectStateIf(quantity == 0L, "open position not found");
            closeSide = quantity > 0L ? OrderSide.SELL : OrderSide.BUY;
        }
        PlaceOrderRequest closeOrder =
                new PlaceOrderRequest(
                        request.userId(),
                        clientOrderId,
                        instrumentId,
                        closeSide,
                        OrderType.MARKET,
                        TimeInForce.IOC,
                        0L,
                        Math.absExact(quantity),
                        marginMode,
                        positionSide,
                        true,
                        false);
        return place(closeOrder);
    }

    private boolean cancelConflictingReduceOnlyOrders(
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            OrderSide closeSide) {
        List<CoreOrderStateView> openOrders =
                requireAeron().openOrders(userId, instrumentId, 0L, 1000);
        if (openOrders == null || openOrders.isEmpty()) {
            return false;
        }
        boolean canceledAny = false;
        for (CoreOrderStateView open : openOrders) {
            if (open == null
                    || !open.reduceOnly()
                    || !open.instrumentId().equalsIgnoreCase(instrumentId)
                    || !open.marginMode().name().equals(marginMode.name())
                    || !open.positionSide().name().equals(positionSide.name())
                    || !open.side().name().equals(closeSide.name())) {
                continue;
            }
            try {
                cancelById(userId, open.orderId());
                canceledAny = true;
            } catch (RuntimeException ignored) {
                // Concurrently filled or canceled; position will be re-read before closing.
            }
        }
        return canceledAny;
    }

    long requireClosePosition(
            ProductLine line,
            long userId,
            String instrumentId,
            MarginMode mode,
            PositionSide side) {
        Guards.requireNonNull(line, "product line is required");
        Guards.rejectStateIf(line == ProductLine.SPOT, "open position not found");
        CoreUserStateView state = requireAeron().userState(userId);
        Guards.rejectStateIf(state == null, () -> "Aeron user state not found: " + userId);
        Guards.rejectStateIf(state.productLine() != line, "Aeron user product line mismatch");
        Guards.rejectIf(
                state.positionMode()
                                == com.surprising.aeron.protocol.CoreProtocolModels.CorePositionMode
                                        .HEDGE
                        && !PositionSide.defaultIfNull(side).isHedgeSide(),
                "positionSide LONG or SHORT is required in HEDGE position mode");
        MarginMode normalizedMode = MarginMode.defaultIfNull(mode);
        PositionSide normalizedSide = PositionSide.defaultIfNull(side);
        for (CorePositionView position : state.positions()) {
            if (position.instrumentId().equalsIgnoreCase(instrumentId)
                    && position.marginMode().name().equals(normalizedMode.name())
                    && position.positionSide().name().equals(normalizedSide.name())
                    && position.signedQuantitySteps() != 0) return position.signedQuantitySteps();
        }
        throw new IllegalStateException("open position not found");
    }

    private TestOrderResponse dryRunOpeningFunds(
            PlaceOrderRequest request, ValidationResult validation) {
        OrderAeronGateway.PreflightResult result = preflight(request);
        if (!result.accepted()) {
            return new TestOrderResponse(
                    false,
                    result.resultCode().name(),
                    validation.instrumentChangeId(),
                    "CORE_PREFLIGHT",
                    currentProductLine().accountTypeCode(),
                    null,
                    0L);
        }
        return new TestOrderResponse(
                true,
                null,
                validation.instrumentChangeId(),
                "ACCEPTED",
                currentProductLine().accountTypeCode(),
                result.view().reservationAsset(),
                result.view().reservedUnits());
    }

    public OrderResponse cancel(CancelOrderRequest request) {
        Guards.rejectIf(
                request.userId() <= 0 || request.orderId() <= 0,
                "userId and orderId must be positive");
        return cancelById(request.userId(), request.orderId());
    }

    OrderResponse cancelById(long userId, long orderId) {
        CommandExecution execution = submitCancelCommand(userId, orderId);
        CoreOrderStateView responseOrder = commandOrder(terminalResponse(execution), orderId);
        OrderResponse canceled = requireOrder(responseOrder, "canceled order missing");
        if (bracketOrderDispatcher != null) {
            bracketOrderDispatcher.onOrderTerminal(orderId);
        }
        return canceled;
    }

    public OrderCommandReceipt cancelCommand(CancelOrderRequest request) {
        Guards.rejectIf(
                request == null || request.userId() <= 0 || request.orderId() <= 0,
                "userId and orderId must be positive");
        requireAeron();
        OrderCommandReceipt receipt = receipt(submitCancelCommand(request.userId(), request.orderId()));
        if (bracketOrderDispatcher != null && receipt != null) {
            bracketOrderDispatcher.onOrderTerminal(request.orderId());
        }
        return receipt;
    }

    public CompletionStage<OrderCommandReceipt> cancelCommandAsync(CancelOrderRequest request) {
        Guards.rejectIf(
                request == null || request.userId() <= 0 || request.orderId() <= 0,
                "userId and orderId must be positive");
        requireAeron();
        return submitCancelCommandAsync(request.userId(), request.orderId())
                .thenApply(
                        execution -> {
                            OrderCommandReceipt receipt = receipt(execution);
                            if (bracketOrderDispatcher != null && receipt != null) {
                                bracketOrderDispatcher.onOrderTerminal(request.orderId());
                            }
                            return receipt;
                        });
    }

    CommandExecution submitCancelCommand(long userId, long orderId) {
        return submit(prepareCancel(userId, orderId));
    }

    CompletionStage<CommandExecution> submitCancelCommandAsync(long userId, long orderId) {
        return submitAsync(prepareCancel(userId, orderId));
    }

    private PreparedCommand prepareCancel(long userId, long orderId) {
        return new PreparedCommand(
                CoreMessageType.CANCEL_ORDER,
                StableOrderIdentity.commandId(configuredProductLine(), userId, "cancel:" + orderId),
                userId,
                TradingCommandCodec.encodeCancelOrder(new CancelOrderCommand(orderId)),
                List.of(orderId),
                CommandKind.CANCEL);
    }

    PlaceOrderCommand buildPlaceCommand(long orderId, PlaceOrderRequest request) {
        long limitPriceTicks = request.orderType() == OrderType.LIMIT ? request.priceTicks() : 0;
        if (request.orderType() == OrderType.MARKET
                && configuredProductLine() == ProductLine.SPOT) {
            Guards.rejectStateIf(bboOrderBook == null, "SPOT market order book is unavailable");
            var book = bboOrderBook.orderBookSnapshot(request.instrumentId(), 1);
            var side = request.side() == OrderSide.BUY ? book.asks() : book.bids();
            Guards.rejectIf(side.isEmpty(), "SPOT_MARKET_LIQUIDITY_UNAVAILABLE");
            limitPriceTicks =
                    MarketPriceProtection.protectedPriceTicks(
                            request.side(),
                            side.getFirst().priceTicks(),
                            properties.getRisk().getMarketMaxSlippagePpm());
        }
        return new PlaceOrderCommand(
                orderId,
                request.instrumentId(),
                side(request.side()),
                limitPriceTicks,
                request.quantitySteps(),
                request.reduceOnly(),
                marginMode(request.marginMode()),
                positionSide(request.positionSide()),
                orderType(request.orderType()),
                timeInForce(request.timeInForce()),
                request.postOnly(),
                requireClientKey(request.clientOrderId(), "clientOrderId"));
    }

    public OrderCommandReceipt receipt(CommandExecution execution) {
        if (execution.outcome() instanceof CoreCommandOutcome.Terminal terminal) {
            CoreResponse response = terminal.response();
            OrderCommandResult result =
                    response.resultCode() == CoreResultCode.MATCHING_PENDING
                            ? null
                            : decodeResult(
                                    execution.kind(),
                                    execution.prospectiveOrderIds(),
                                    response.data());
            return responseReceipt(
                    configuredProductLine(),
                    execution.commandId(),
                    execution.prospectiveOrderIds(),
                    response.resultCode(),
                    result);
        }
        if (execution.outcome() instanceof CoreCommandOutcome.ResultUnknown) {
            return unknownReceipt(
                    configuredProductLine(),
                    execution.commandId(),
                    execution.prospectiveOrderIds());
        }
        return rejectedReceipt(
                execution.commandId(),
                execution.prospectiveOrderIds(),
                (CoreCommandOutcome.NotAccepted) execution.outcome());
    }

    ProductLine configuredProductLine() {
        return requireProductLine(properties.getProductLine());
    }

    private static ProductLine requireProductLine(ProductLine productLine) {
        Guards.rejectStateIf(productLine == null, "trading provider product line is required");
        return productLine;
    }

    OrderAeronGateway requireAeron() {
        Guards.rejectStateIf(aeron == null, "Aeron order gateway is required");
        return aeron;
    }

    ProductLine requireCurrentProductLine(ProductLine productLine) {
        Guards.rejectIf(
                productLine != currentProductLine(), "product line does not match this order core");
        return productLine;
    }

    private TestOrderResponse testRejected(ValidationResult validation, String stage) {
        return new TestOrderResponse(
                false,
                validation.rejectReason(),
                validation.instrumentChangeId(),
                stage,
                null,
                null,
                0L);
    }

    private PlaceOrderRequest normalize(PlaceOrderRequest request) {
        return OrderRequestNormalizer.normalize(request, currentProductLine(), bboOrderBook);
    }

    public ProductLine currentProductLine() {
        return properties.getProductLine();
    }

    record PreparedCommand(
            CoreMessageType type,
            UUID commandId,
            long userId,
            byte[] payload,
            List<Long> orderIds,
            CommandKind kind) {}

    public enum CommandKind {
        PLACE,
        CANCEL,
        REPLACE,
        AMEND,
        PLACE_BATCH,
        CANCEL_BATCH,
        AMEND_BATCH
    }

    public record CommandExecution(
            UUID commandId,
            List<Long> prospectiveOrderIds,
            CoreCommandOutcome outcome,
            CommandKind kind) {
        public CommandExecution {
            Guards.rejectIf(
                    commandId == null
                            || Guards.isEmpty(prospectiveOrderIds)
                            || outcome == null
                            || kind == null,
                    "invalid order command execution");
            prospectiveOrderIds = List.copyOf(prospectiveOrderIds);
        }
    }
}
