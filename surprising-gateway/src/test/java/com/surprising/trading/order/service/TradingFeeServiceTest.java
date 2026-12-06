package com.surprising.trading.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.cache.FeeScheduleSnapshotCache;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.*;
import com.surprising.trading.api.utils.AdminCursorPage.Cursor;
import com.surprising.trading.order.config.TradingOrderProperties;
import com.surprising.trading.order.model.OrderDomainModels.*;
import com.surprising.trading.order.repository.OrderFeeRepository;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TradingFeeServiceTest {

    @Test
    void effectiveFeeUsesCurrentInstrumentChangeIdWhenVersionIsNotProvided() {
        OrderFeeRepository feeRepository = mock(OrderFeeRepository.class);
        InstrumentSnapshotRuleLookup instrumentRuleLookup =
                mock(InstrumentSnapshotRuleLookup.class);
        OrderFeeSnapshotLookup feeSnapshotLookup = mock(OrderFeeSnapshotLookup.class);
        TradingFeeService service = service(feeRepository, instrumentRuleLookup, feeSnapshotLookup);

        when(instrumentRuleLookup.currentRule("1")).thenReturn(Optional.of(rule(7L)));
        when(feeSnapshotLookup.lookup(any(), eq(1001L), eq("1"), eq(7L), any()))
                .thenReturn(
                        Optional.of(
                                new OrderFeeSnapshot(
                                        ProductLine.LINEAR_PERPETUAL, -50L, 350L, "VIP_SYMBOL")));

        var response = service.effectiveFee(1001L, "1", 0L);

        assertThat(response.userId()).isEqualTo(1001L);
        assertThat(response.productLine()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
        assertThat(response.instrumentId()).isEqualTo("1");
        assertThat(response.changeId()).isEqualTo(7L);
        String wire = new tools.jackson.databind.ObjectMapper().writeValueAsString(response);
        assertThat(wire).contains("\"changeId\":7").doesNotContain("instrumentChangeId");
        assertThat(response.makerFeeRatePpm()).isEqualTo(-50L);
        assertThat(response.takerFeeRatePpm()).isEqualTo(350L);
        assertThat(response.source()).isEqualTo("VIP_SYMBOL");
    }

    @Test
    void effectiveFeeRejectsRequestedProductLineMismatch() {
        OrderFeeRepository feeRepository = mock(OrderFeeRepository.class);
        InstrumentSnapshotRuleLookup instrumentRuleLookup =
                mock(InstrumentSnapshotRuleLookup.class);
        OrderFeeSnapshotLookup feeSnapshotLookup = mock(OrderFeeSnapshotLookup.class);
        TradingFeeService service = service(feeRepository, instrumentRuleLookup, feeSnapshotLookup);

        when(feeSnapshotLookup.lookup(any(), eq(1001L), eq("1"), eq(7L), any()))
                .thenReturn(
                        Optional.of(
                                new OrderFeeSnapshot(
                                        ProductLine.INVERSE_PERPETUAL, -50L, 350L, "VIP_SYMBOL")));

        assertThatThrownBy(() -> service.effectiveFee(1001L, "1", 7L, ProductLine.LINEAR_PERPETUAL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("fee schedule unavailable for productLine");
    }

    @Test
    void upsertSchedulePublishesLocalFactWithoutWritingDatabase() {
        OrderFeeRepository feeRepository = mock(OrderFeeRepository.class);
        InstrumentSnapshotRuleLookup instrumentRuleLookup =
                mock(InstrumentSnapshotRuleLookup.class);
        FeeScheduleEventPublisher publisher = mock(FeeScheduleEventPublisher.class);
        FeePolicyCoreImporter coreImporter = mock(FeePolicyCoreImporter.class);
        TradingFeeService service =
                service(
                        feeRepository,
                        instrumentRuleLookup,
                        null,
                        publisher,
                        ProductLine.LINEAR_PERPETUAL,
                        coreImporter);
        Instant effectiveTime = Instant.parse("2026-07-01T00:00:00Z");
        FeeScheduleUpsertRequest request =
                new FeeScheduleUpsertRequest(
                        777L,
                        ProductLine.LINEAR_PERPETUAL,
                        1001L,
                        "1",
                        -50L,
                        350L,
                        FeeScheduleSourceType.VIP,
                        "VIP3",
                        "vip tier",
                        FeeScheduleStatus.ACTIVE,
                        effectiveTime,
                        null);

        FeeScheduleResponse response = service.upsertSchedule(request);

        assertThat(response.feeScheduleId()).isEqualTo(777L);
        assertThat(response.productLine()).isEqualTo(ProductLine.LINEAR_PERPETUAL);
        verify(coreImporter).importPolicy(response);
        verify(publisher).publish(eq(response));
        org.mockito.Mockito.verifyNoInteractions(feeRepository);
    }

    @Test
    void querySchedulesUsesBoundPageAndChecksProductLine() {
        OrderFeeRepository feeRepository = mock(OrderFeeRepository.class);
        InstrumentSnapshotRuleLookup instrumentRuleLookup =
                mock(InstrumentSnapshotRuleLookup.class);
        TradingFeeService service =
                service(feeRepository, instrumentRuleLookup, null, ProductLine.LINEAR_DELIVERY);
        FeeScheduleQueryResponse expected =
                new FeeScheduleQueryResponse(0, List.of(), "next", true, "updatedAt.asc", 50);

        var query =
                new FeeSchedulePageQuery(
                        50, new Cursor(Instant.EPOCH, 9L), FeeSchedulePageQuery.Order.UPDATED_ASC);
        when(feeRepository.querySchedulesPage(
                        ProductLine.LINEAR_DELIVERY, 1001L, "1", FeeScheduleStatus.ACTIVE, query))
                .thenReturn(expected);

        FeeScheduleQueryResponse response =
                service.querySchedules(
                        ProductLine.LINEAR_DELIVERY, 1001L, "1", FeeScheduleStatus.ACTIVE, query);

        assertThat(response).isEqualTo(expected);
        verify(feeRepository)
                .querySchedulesPage(
                        ProductLine.LINEAR_DELIVERY, 1001L, "1", FeeScheduleStatus.ACTIVE, query);
    }

    private InstrumentRule rule(long version) {
        return new InstrumentRule(
                "1",
                version,
                "TRADING",
                ContractType.LINEAR_PERPETUAL,
                Set.of("LIMIT", "MARKET"),
                Set.of("GTC", "IOC"),
                true,
                true,
                true,
                1L,
                100_000L,
                1L,
                1_000_000_000L,
                10_000L,
                100_000_000L,
                10_000L);
    }

    private TradingFeeService service(
            OrderFeeRepository feeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup) {
        return service(
                feeRepository,
                instrumentRuleLookup,
                feeSnapshotLookup,
                ProductLine.LINEAR_PERPETUAL);
    }

    private TradingFeeService service(
            OrderFeeRepository feeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup,
            ProductLine productLine) {
        return service(
                feeRepository,
                instrumentRuleLookup,
                feeSnapshotLookup,
                mock(FeeScheduleEventPublisher.class),
                productLine);
    }

    private TradingFeeService service(
            OrderFeeRepository feeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup,
            FeeScheduleEventPublisher publisher) {
        return service(
                feeRepository,
                instrumentRuleLookup,
                feeSnapshotLookup,
                publisher,
                ProductLine.LINEAR_PERPETUAL,
                mock(FeePolicyCoreImporter.class));
    }

    private TradingFeeService service(
            OrderFeeRepository feeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup,
            FeeScheduleEventPublisher publisher,
            ProductLine productLine) {
        return service(
                feeRepository,
                instrumentRuleLookup,
                feeSnapshotLookup,
                publisher,
                productLine,
                mock(FeePolicyCoreImporter.class));
    }

    private TradingFeeService service(
            OrderFeeRepository feeRepository,
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderFeeSnapshotLookup feeSnapshotLookup,
            FeeScheduleEventPublisher publisher,
            ProductLine productLine,
            FeePolicyCoreImporter coreImporter) {
        TradingOrderProperties properties = new TradingOrderProperties();
        properties.getKafka().setProductLine(productLine);
        return new TradingFeeService(
                feeRepository,
                instrumentRuleLookup,
                feeSnapshotLookup,
                publisher,
                new FeeScheduleSnapshotCache(),
                properties,
                coreImporter);
    }
}
