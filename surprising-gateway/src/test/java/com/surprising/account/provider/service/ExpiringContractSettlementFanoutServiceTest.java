package com.surprising.account.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.account.provider.config.AccountProperties;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreResponse;
import com.surprising.aeron.protocol.CoreSettlementProgressCodec;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ExpiringContractSettlementFanoutServiceTest {

    private static final Instant SETTLEMENT_TIME = Instant.parse("2026-07-01T08:00:00Z");

    @Test
    void submitsOneDeliverySettlementCommand() {
        AccountAeronGateway aeron = mock(AccountAeronGateway.class);
        AccountProperties properties = properties(ProductLine.LINEAR_DELIVERY);
        var service = new ExpiringContractSettlementFanoutService(aeron, properties);
        var event =
                new DeliverySettlementEvent(
                        "51",
                        4,
                        ContractType.LINEAR_DELIVERY,
                        100,
                        SETTLEMENT_TIME,
                        SETTLEMENT_TIME,
                        ContractSettlementMethod.CASH,
                        InstrumentStatus.CLOSED,
                        SETTLEMENT_TIME,
                        null);
        stubCompleted(aeron);

        assertThat(service.fanout(event)).isEqualTo(1);

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron)
                .command(
                        eq(CoreMessageType.SETTLE_INSTRUMENT),
                        org.mockito.ArgumentMatchers.any(),
                        eq(0L),
                        payload.capture());
        assertThat(TradingCommandCodec.decodeSettleInstrument(payload.getValue()))
                .isEqualTo(new SettleInstrumentCommand(SETTLEMENT_TIME.toEpochMilli(), "51", 100));
    }

    @Test
    void submitsOneOptionExerciseCommand() {
        AccountAeronGateway aeron = mock(AccountAeronGateway.class);
        AccountProperties properties = properties(ProductLine.OPTION);
        var service = new ExpiringContractSettlementFanoutService(aeron, properties);
        var event = optionEvent(71_000_000, true);
        stubCompleted(aeron);

        assertThat(service.fanout(event)).isEqualTo(1);

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron)
                .command(
                        eq(CoreMessageType.SETTLE_INSTRUMENT),
                        org.mockito.ArgumentMatchers.any(),
                        eq(0L),
                        payload.capture());
        assertThat(TradingCommandCodec.decodeSettleInstrument(payload.getValue()))
                .isEqualTo(
                        new SettleInstrumentCommand(SETTLEMENT_TIME.toEpochMilli(), "45", 71_000));
    }

    @Test
    void rejectsMissingOptionPrecisionAndUnalignedSettlementBeforeCoreRequests() {
        var aeron = mock(AccountAeronGateway.class);
        var service =
                new ExpiringContractSettlementFanoutService(aeron, properties(ProductLine.OPTION));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.fanout(optionEvent(71_000_000, false)))
                .hasMessageContaining("snapshot");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> service.fanout(optionEvent(71_000_001, true)))
                .hasMessageContaining("tick");
        org.mockito.Mockito.verifyNoInteractions(aeron);
    }

    @Test
    void otmOptionWithSubTickUnderlyingSettlementSubmitsStrikeTicksWithoutPoisoningOutbox() {
        var aeron = mock(AccountAeronGateway.class);
        stubCompleted(aeron);
        var service =
                new ExpiringContractSettlementFanoutService(aeron, properties(ProductLine.OPTION));
        // CALL strike = 70_000_000, tick = 1000, underlying = 65_123_456 (OTM, sub-tick)
        var event = optionEvent(65_123_456, true);
        assertThat(service.fanout(event)).isEqualTo(1);
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron)
                .command(
                        eq(CoreMessageType.SETTLE_INSTRUMENT),
                        org.mockito.ArgumentMatchers.any(),
                        eq(0L),
                        payload.capture());
        assertThat(TradingCommandCodec.decodeSettleInstrument(payload.getValue()))
                .isEqualTo(
                        new SettleInstrumentCommand(SETTLEMENT_TIME.toEpochMilli(), "45", 70_000));
    }

    private OptionExerciseEvent optionEvent(long price, boolean withSnapshot) {
        var snapshot = mock(com.surprising.instrument.api.model.InstrumentResponse.class);
        when(snapshot.instrumentId()).thenReturn(45);
        when(snapshot.changeId()).thenReturn(6L);
        when(snapshot.instrumentType())
                .thenReturn(
                        com.surprising.instrument.api.model.InstrumentApiModels.InstrumentType
                                .OPTION);
        when(snapshot.contractType()).thenReturn(ContractType.VANILLA_OPTION);
        when(snapshot.underlyingInstrumentId()).thenReturn("1");
        when(snapshot.underlyingProductLine()).thenReturn(ProductLine.SPOT);
        when(snapshot.strikePriceUnits()).thenReturn(70_000_000L);
        when(snapshot.optionType()).thenReturn(OptionType.CALL);
        when(snapshot.optionExerciseStyle()).thenReturn(OptionExerciseStyle.EUROPEAN);
        when(snapshot.status()).thenReturn(InstrumentStatus.CLOSED);
        when(snapshot.priceTickUnits()).thenReturn(1000L);
        return new OptionExerciseEvent(
                "45",
                6,
                "1",
                ProductLine.SPOT,
                70_000_000,
                price,
                1000,
                OptionType.CALL,
                OptionExerciseStyle.EUROPEAN,
                SETTLEMENT_TIME,
                SETTLEMENT_TIME,
                ContractSettlementMethod.CASH,
                InstrumentStatus.CLOSED,
                SETTLEMENT_TIME,
                withSnapshot ? snapshot : null);
    }

    @Test
    void resumesSettlementFromCoreCursor() {
        AccountAeronGateway aeron = mock(AccountAeronGateway.class);
        AccountProperties properties = properties(ProductLine.LINEAR_DELIVERY);
        var service = new ExpiringContractSettlementFanoutService(aeron, properties);
        var event =
                new DeliverySettlementEvent(
                        "51",
                        4,
                        ContractType.LINEAR_DELIVERY,
                        100,
                        SETTLEMENT_TIME,
                        SETTLEMENT_TIME,
                        ContractSettlementMethod.CASH,
                        InstrumentStatus.CLOSED,
                        SETTLEMENT_TIME,
                        null);
        long settlementId = SETTLEMENT_TIME.toEpochMilli();
        when(aeron.query(eq(CoreMessageType.SETTLEMENT_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreSettlementProgressCodec.encode(
                                        new CoreSettlementProgressView(
                                                settlementId, false, 42, 0))));
        when(aeron.command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                1,
                                CoreSettlementProgressCodec.encode(
                                        new CoreSettlementProgressView(settlementId, true, 0, 1))));

        service.fanout(event);

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron)
                .command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), payload.capture());
        assertThat(TradingCommandCodec.decodeSettleInstrument(payload.getValue()).cursorUserId())
                .isEqualTo(42);
    }

    @Test
    void acceptsDescendingOrderPages() {
        var aeron = mock(AccountAeronGateway.class);
        stubCompleted(aeron);
        when(aeron.command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), any()))
                .thenReturn(
                        response(new CoreSettlementProgressView(id(), false, false, 100, 0, 16, 0)))
                .thenReturn(
                        response(new CoreSettlementProgressView(id(), false, false, 50, 0, 16, 0)))
                .thenReturn(response(new CoreSettlementProgressView(id(), true, 0, 1)));
        new ExpiringContractSettlementFanoutService(aeron, properties(ProductLine.LINEAR_DELIVERY))
                .fanout(event());
        var payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron, times(3))
                .command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), payload.capture());
        assertThat(
                        payload.getAllValues().stream()
                                .map(TradingCommandCodec::decodeSettleInstrument)
                                .map(SettleInstrumentCommand::cursorOrderId))
                .containsExactly(0L, 100L, 50L);
    }

    @Test
    void retriesBlockedPageWithFreshTransportIdentity() {
        var aeron = mock(AccountAeronGateway.class);
        stubCompleted(aeron);
        var blocked = new CoreSettlementProgressView(id(), false, true, 0, 42, 0, 0, 20);
        when(aeron.query(eq(CoreMessageType.SETTLEMENT_PROGRESS_QUERY), any(), any()))
                .thenReturn(response(blocked));
        when(aeron.command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), any()))
                .thenReturn(response(blocked))
                .thenReturn(response(new CoreSettlementProgressView(id(), true, 0, 1)));
        var service =
                new ExpiringContractSettlementFanoutService(
                        aeron, properties(ProductLine.LINEAR_DELIVERY));
        assertThatThrownBy(() -> service.fanout(event())).hasMessageContaining("awaits insurance");
        assertThat(service.fanout(event())).isEqualTo(1);
        var ids = ArgumentCaptor.forClass(UUID.class);
        var payload = ArgumentCaptor.forClass(byte[].class);
        verify(aeron, times(2))
                .command(
                        eq(CoreMessageType.SETTLE_INSTRUMENT),
                        ids.capture(),
                        eq(0L),
                        payload.capture());
        assertThat(ids.getAllValues().get(0)).isNotEqualTo(ids.getAllValues().get(1));
        assertThat(
                        payload.getAllValues().stream()
                                .map(TradingCommandCodec::decodeSettleInstrument)
                                .map(SettleInstrumentCommand::cursorUserId))
                .containsExactly(42L, 42L);
    }

    @Test
    void queryFailureMustNotAcknowledgeLifecycleEvent() {
        var aeron = mock(AccountAeronGateway.class);
        when(aeron.query(eq(CoreMessageType.SETTLEMENT_PROGRESS_QUERY), any(), any()))
                .thenThrow(new IllegalStateException("offline"));
        var service =
                new ExpiringContractSettlementFanoutService(
                        aeron, properties(ProductLine.LINEAR_DELIVERY));
        assertThatThrownBy(() -> service.fanout(event())).hasMessage("offline");
        verify(aeron, never()).command(any(), any(), eq(0L), any());
    }

    @Test
    void rejectedCommandMustNotBeReplacedByAnEmptyProgressQuery() {
        var aeron = mock(AccountAeronGateway.class);
        stubCompleted(aeron);
        when(aeron.command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), any()))
                .thenReturn(new CoreResponse(ResponseStatus.REJECTED, 0));
        var service =
                new ExpiringContractSettlementFanoutService(
                        aeron, properties(ProductLine.LINEAR_DELIVERY));
        assertThatThrownBy(() -> service.fanout(event())).hasMessageContaining("command rejected");
    }

    private static long id() {
        return SETTLEMENT_TIME.toEpochMilli();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value =
                    com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance.Mode
                            .class,
            names = {"SETTLEMENT", "CLOSED"})
    void laterExpiryAcknowledgesOnlyFullyClosedAdministrativeClearance(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance.Mode mode) {
        var aeron = mock(AccountAeronGateway.class);
        when(aeron.query(eq(CoreMessageType.SETTLEMENT_PROGRESS_QUERY), any(), any()))
                .thenReturn(response(new CoreSettlementProgressView(7, true, 0, 2)));
        when(aeron.query(eq(CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                com.surprising.aeron.protocol.CoreMaintenanceCodec.encodePage(
                                        new com.surprising.aeron.protocol.CoreMaintenanceCodec.Page(
                                                new com.surprising.aeron.protocol.CoreProtocolModels
                                                        .CoreInstrumentMaintenance(7, mode, 120),
                                                java.util.List.of(),
                                                false))));
        var service =
                new ExpiringContractSettlementFanoutService(
                        aeron, properties(ProductLine.LINEAR_DELIVERY));
        if (mode
                == com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance.Mode
                        .CLOSED) assertThat(service.fanout(event())).isEqualTo(1);
        else
            assertThatThrownBy(() -> service.fanout(event()))
                    .hasMessageContaining("progress mismatch");
        verify(aeron, never()).command(any(), any(), eq(0L), any());
    }

    private static DeliverySettlementEvent event() {
        return new DeliverySettlementEvent(
                "51",
                4,
                ContractType.LINEAR_DELIVERY,
                100,
                SETTLEMENT_TIME,
                SETTLEMENT_TIME,
                ContractSettlementMethod.CASH,
                InstrumentStatus.CLOSED,
                SETTLEMENT_TIME,
                null);
    }

    private static CoreResponse response(CoreSettlementProgressView progress) {
        return new CoreResponse(
                ResponseStatus.APPLIED, 1, CoreSettlementProgressCodec.encode(progress));
    }

    private static void stubCompleted(AccountAeronGateway aeron) {
        when(aeron.query(eq(CoreMessageType.SETTLEMENT_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreSettlementProgressCodec.encode(
                                        new CoreSettlementProgressView(0, true, 0, 0))));
        when(aeron.command(eq(CoreMessageType.SETTLE_INSTRUMENT), any(), eq(0L), any()))
                .thenReturn(response(new CoreSettlementProgressView(id(), true, 0, 0)));
    }

    private static AccountProperties properties(ProductLine productLine) {
        AccountProperties properties = new AccountProperties();
        properties.setProductLine(productLine);
        return properties;
    }
}
