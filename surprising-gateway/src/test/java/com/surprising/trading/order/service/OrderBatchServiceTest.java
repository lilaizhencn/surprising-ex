package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreResponse;
import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.PlaceOrderRequest;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.order.config.TradingOrderProperties;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class OrderBatchServiceTest {

    private final OrderAeronGateway aeron = mock(OrderAeronGateway.class);
    private OrderService service;

    @BeforeEach
    void setUp() {
        TradingOrderProperties properties = new TradingOrderProperties();
        properties.getKafka().setProductLine(ProductLine.LINEAR_PERPETUAL);
        service =
                new OrderService(
                        properties,
                        null,
                        aeron,
                        null,
                        org.mockito.Mockito.mock(
                                com.surprising.trading.matching.service.MatchingMarketDataService
                                        .class),
                        null,
                        null,
                        null);
        when(aeron.commandOutcome(any(), any(), anyLong(), any(byte[].class)))
                .thenReturn(
                        new CoreCommandOutcome.Terminal(
                                new CoreResponse(
                                        ResponseStatus.APPLIED,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        1L,
                                        new byte[0])));
    }

    @Test
    void usesOneRoundTripAndReplaysOriginalAggregate() {
        List<PlaceOrderRequest> requests =
                java.util.stream.IntStream.range(0, 20)
                        .mapToObj(index -> place("place-" + index))
                        .toList();
        CoreOrderBatchResult aggregate =
                new CoreOrderBatchResult(
                        java.util.stream.IntStream.range(0, 20)
                                .mapToObj(index ->
                                        new CoreOrderBatchResult.Item(
                                                index,
                                                30_000L + index,
                                                0L,
                                                0L,
                                                ResponseStatus.APPLIED,
                                                CoreResultCode.NONE,
                                                null,
                                                List.of()))
                                .toList());
        when(aeron.commandOutcome(
                        eq(CoreMessageType.PLACE_ORDER_BATCH),
                        any(UUID.class),
                        eq(1001L),
                        any(byte[].class)))
                .thenReturn(
                        new CoreCommandOutcome.Terminal(
                                new CoreResponse(
                                        ResponseStatus.APPLIED,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        1L,
                                        com.surprising.aeron.protocol.TradingOrderBatchCodec
                                                .encodeResult(aggregate))));

        OrderService.CommandExecution first =
                service.submitPlaceBatchCommand("place-batch", requests);
        OrderService.CommandExecution second =
                service.submitPlaceBatchCommand("place-batch", requests);

        assertThat(first.commandId()).isEqualTo(second.commandId());
        OrderCommandReceipt firstReceipt = service.receipt(first);
        OrderCommandReceipt replayReceipt = service.receipt(second);
        assertThat(replayReceipt).isEqualTo(firstReceipt);
        assertThat(firstReceipt.commandResultUrl())
                .isEqualTo(
                        OrderCommandReceipt.commandResultUrl(first.commandId())
                                + "?productLine=LINEAR_PERPETUAL");
        assertThat(firstReceipt.prospectiveOrderIds()).hasSize(20);
        assertThat(firstReceipt.result()).isInstanceOf(OrderBatchResponse.class);
        assertThat(((OrderBatchResponse) firstReceipt.result()).results())
                .extracting(value -> value.index())
                .containsExactlyElementsOf(
                        java.util.stream.IntStream.range(0, 20).boxed().toList());
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron, times(2))
                .commandOutcome(
                        eq(CoreMessageType.PLACE_ORDER_BATCH),
                        eq(first.commandId()),
                        eq(1001L),
                        payload.capture());
        assertThat(payload.getAllValues()).hasSize(2);
        assertThat(
                        com.surprising.aeron.protocol.TradingOrderBatchCodec.decodePlaceOrderBatch(
                                        payload.getAllValues().getFirst())
                                .items())
                .hasSize(20);
    }

    @Test
    void mapsTerminalConflictOrderCheckBackpressureAndUnknownWithoutFallback() {
        UUID commandId = UUID.fromString("55555555-5555-5555-5555-555555555555");
        OrderService.CommandExecution conflict =
                new OrderService.CommandExecution(
                        commandId,
                        List.of(7001L),
                        new CoreCommandOutcome.Terminal(
                                new CoreResponse(
                                        ResponseStatus.REJECTED,
                                        ResponseStatus.REJECTED,
                                        CoreResultCode.IDEMPOTENCY_CONFLICT,
                                        4L,
                                        new byte[0])),
                        OrderService.CommandKind.PLACE);
        OrderCommandReceipt conflictReceipt = service.receipt(conflict);
        assertThat(conflictReceipt.outcome()).isEqualTo("TERMINAL");
        assertThat(conflictReceipt.code()).isEqualTo("IDEMPOTENCY_CONFLICT");

        OrderService.CommandExecution backpressure =
                new OrderService.CommandExecution(
                        commandId,
                        List.of(7001L),
                        new CoreCommandOutcome.NotAccepted(
                                CoreCommandOutcome.NotAcceptedReason.CLIENT_BACKPRESSURED, -1L),
                        OrderService.CommandKind.PLACE);
        OrderCommandReceipt backpressureReceipt = service.receipt(backpressure);
        assertThat(backpressureReceipt.outcome()).isEqualTo("NOT_ACCEPTED");
        assertThat(backpressureReceipt.code()).isEqualTo("CLIENT_BACKPRESSURED");
        assertThat(backpressureReceipt.commandResultUrl()).isNull();
        assertThat(backpressureReceipt.rawOfferResult()).isEqualTo(-1L);

        OrderService.CommandExecution unknown =
                new OrderService.CommandExecution(
                        commandId,
                        List.of(7001L),
                        new CoreCommandOutcome.ResultUnknown(commandId),
                        OrderService.CommandKind.PLACE);
        OrderCommandReceipt unknownReceipt = service.receipt(unknown);
        assertThat(unknownReceipt.outcome()).isEqualTo("RESULT_UNKNOWN");
        assertThat(unknownReceipt.code()).isEqualTo("RESULT_UNKNOWN");
        assertThat(unknownReceipt.commandResultUrl())
                .isEqualTo(
                        OrderCommandReceipt.commandResultUrl(commandId)
                                + "?productLine=LINEAR_PERPETUAL");
    }

    @Test
    void preservesMatchingPendingForInitialReceiptAndCommandResultQuery() {
        UUID commandId = UUID.fromString("66666666-6666-6666-6666-666666666666");
        CoreResponse pendingResponse =
                new CoreResponse(
                        ResponseStatus.OK,
                        ResponseStatus.OK,
                        CoreResultCode.MATCHING_PENDING,
                        4L,
                        new byte[0]);
        OrderService.CommandExecution execution =
                new OrderService.CommandExecution(
                        commandId,
                        List.of(7001L),
                        new CoreCommandOutcome.Terminal(pendingResponse),
                        OrderService.CommandKind.PLACE);
        when(aeron.commandResult(commandId)).thenReturn(pendingResponse);

        OrderCommandReceipt initial = service.receipt(execution);
        OrderCommandReceipt queried = service.commandResultFromCore(commandId);

        assertThat(initial.outcome()).isEqualTo("MATCHING_PENDING");
        assertThat(initial.code()).isEqualTo("MATCHING_PENDING");
        assertThat(initial.commandId()).isEqualTo(commandId);
        assertThat(initial.commandResultUrl())
                .isEqualTo(
                        OrderCommandReceipt.commandResultUrl(commandId)
                                + "?productLine=LINEAR_PERPETUAL");
        assertThat(queried.outcome()).isEqualTo("MATCHING_PENDING");
        assertThat(queried.code()).isEqualTo("MATCHING_PENDING");
        assertThat(queried.commandId()).isEqualTo(commandId);
        assertThat(queried.commandResultUrl())
                .isEqualTo(
                        OrderCommandReceipt.commandResultUrl(commandId)
                                + "?productLine=LINEAR_PERPETUAL");
    }

    @Test
    void maximumAmendAndCancelBatchesUseOneNativeGatewayCallEach() {
        List<AmendOrderRequest> amends =
                java.util.stream.IntStream.range(0, 20)
                        .mapToObj(index ->
                                new AmendOrderRequest(
                                        1001L,
                                        10_000L + index,
                                        "amend-" + index,
                                        60_000L + index,
                                        2L,
                                        TimeInForce.GTC,
                                        false,
                                        "request-" + index))
                        .toList();
        List<CancelOrderRequest> cancels =
                java.util.stream.IntStream.range(0, 50)
                        .mapToObj(index -> new CancelOrderRequest(1001L, 20_000L + index))
                        .toList();

        service.submitAmendBatchCommand("amend-batch", amends);
        service.submitCancelBatchCommand("cancel-batch", cancels);

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron)
                .commandOutcome(
                        eq(CoreMessageType.AMEND_ORDER_BATCH),
                        any(UUID.class),
                        eq(1001L),
                        payload.capture());
        verify(aeron)
                .commandOutcome(
                        eq(CoreMessageType.CANCEL_ORDER_BATCH),
                        any(UUID.class),
                        eq(1001L),
                        payload.capture());
        assertThat(
                        com.surprising.aeron.protocol.TradingOrderBatchCodec.decodeAmendOrderBatch(
                                        payload.getAllValues().getFirst())
                                .items())
                .hasSize(20);
        assertThat(
                        com.surprising.aeron.protocol.TradingOrderBatchCodec.decodeCancelOrderBatch(
                                        payload.getAllValues().getLast())
                                .items())
                .hasSize(50);
    }

    private static PlaceOrderRequest place(String clientOrderId) {
        return new PlaceOrderRequest(
                1001L,
                clientOrderId,
                "1",
                OrderSide.BUY,
                OrderType.LIMIT,
                TimeInForce.GTC,
                60_000L,
                2L,
                MarginMode.CROSS,
                PositionSide.NET,
                false,
                false);
    }
}
