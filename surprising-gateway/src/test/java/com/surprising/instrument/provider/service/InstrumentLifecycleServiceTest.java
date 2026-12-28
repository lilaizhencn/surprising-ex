package com.surprising.instrument.provider.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.provider.config.InstrumentProperties;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class InstrumentLifecycleServiceTest {

    @Test
    void advancesExpiredAndSettledContractsIndependently() {
        InstrumentStorageService storageService = mock(InstrumentStorageService.class);
        InstrumentService instrumentService = mock(InstrumentService.class);
        InstrumentLifecycleReadinessService readinessService =
                mock(InstrumentLifecycleReadinessService.class);
        InstrumentProperties properties = new InstrumentProperties();
        properties.getLifecycle().setBatchSize(3);
        InstrumentResponse expired = delivery("BTC-USDT-260327", InstrumentStatus.TRADING);
        InstrumentResponse settling = option("BTC-USDT-260327-50000-C", InstrumentStatus.SETTLING);
        when(storageService.expiringContractsDue(any(Instant.class), eq(3)))
                .thenReturn(List.of(expired));
        when(storageService.settlingContractsDue(any(Instant.class), eq(3)))
                .thenReturn(List.of(settling));
        when(instrumentService.updateStatus(
                        1, ProductLine.LINEAR_DELIVERY, InstrumentStatus.SETTLING))
                .thenReturn(expired);
        when(readinessService.isReady(ProductLine.OPTION, "1", 2L)).thenReturn(true);

        new InstrumentLifecycleService(
                        storageService, instrumentService, readinessService, properties)
                .advanceLifecycle();

        verify(instrumentService)
                .updateStatus(1, ProductLine.LINEAR_DELIVERY, InstrumentStatus.SETTLING);
        // 定时任务只能确认排水条件，结算价确认和 CLOSED 事件必须走唯一管理入口。
        verify(instrumentService, never()).closeForSettlement(1);
    }

    @Test
    void skipsLifecycleWhenDisabled() {
        InstrumentStorageService storageService = mock(InstrumentStorageService.class);
        InstrumentService instrumentService = mock(InstrumentService.class);
        InstrumentLifecycleReadinessService readinessService =
                mock(InstrumentLifecycleReadinessService.class);
        InstrumentProperties properties = new InstrumentProperties();
        properties.getLifecycle().setEnabled(false);

        new InstrumentLifecycleService(
                        storageService, instrumentService, readinessService, properties)
                .advanceLifecycle();

        verify(storageService, never())
                .expiringContractsDue(any(Instant.class), org.mockito.ArgumentMatchers.anyInt());
        verify(storageService, never())
                .settlingContractsDue(any(Instant.class), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void keepsSettlingUntilEveryDrainComponentIsReady() {
        InstrumentStorageService storageService = mock(InstrumentStorageService.class);
        InstrumentService instrumentService = mock(InstrumentService.class);
        InstrumentLifecycleReadinessService readinessService =
                mock(InstrumentLifecycleReadinessService.class);
        InstrumentProperties properties = new InstrumentProperties();
        InstrumentResponse settling = delivery("BTC-USDT-260327", InstrumentStatus.SETTLING);
        when(storageService.expiringContractsDue(any(Instant.class), eq(100)))
                .thenReturn(List.of());
        when(storageService.settlingContractsDue(any(Instant.class), eq(100)))
                .thenReturn(List.of(settling));
        when(readinessService.isReady(ProductLine.LINEAR_DELIVERY, "1", 2L)).thenReturn(false);

        new InstrumentLifecycleService(
                        storageService, instrumentService, readinessService, properties)
                .advanceLifecycle();

        verify(instrumentService, never()).closeForSettlement(1);
    }

    @Test
    void autoClosesSettlingContractWhenThirtyMinuteTwapIsReady() {
        InstrumentStorageService storageService = mock(InstrumentStorageService.class);
        InstrumentService instrumentService = mock(InstrumentService.class);
        InstrumentLifecycleReadinessService readinessService =
                mock(InstrumentLifecycleReadinessService.class);
        com.surprising.price.mark.service.MarkPriceService markPriceService =
                mock(com.surprising.price.mark.service.MarkPriceService.class);
        InstrumentProperties properties = new InstrumentProperties();
        InstrumentResponse settling = delivery("BTC-USDT-260327", InstrumentStatus.SETTLING);
        when(storageService.expiringContractsDue(any(Instant.class), eq(100)))
                .thenReturn(List.of());
        when(storageService.settlingContractsDue(any(Instant.class), eq(100)))
                .thenReturn(List.of(settling));
        when(readinessService.isReady(ProductLine.LINEAR_DELIVERY, "1", 2L)).thenReturn(true);
        var twap =
                new com.surprising.price.mark.service.SettlementTwapCalculator.TwapSettlementPrice(
                        new java.math.BigDecimal("50000.00"),
                        50_000_000_000L,
                        50_000_000L,
                        60,
                        settling.expiryTime().minusSeconds(1800),
                        settling.expiryTime());
        when(markPriceService.settlementTwap(
                        eq("1"),
                        eq(settling.expiryTime()),
                        any(Long.class),
                        eq(settling.priceTickUnits()),
                        eq(settling.pricePrecision())))
                .thenReturn(java.util.Optional.of(twap));

        new InstrumentLifecycleService(
                        storageService,
                        instrumentService,
                        readinessService,
                        properties,
                        markPriceService)
                .advanceLifecycle();

        verify(instrumentService)
                .closeForSettlement(
                        eq(1),
                        eq(ProductLine.LINEAR_DELIVERY),
                        eq(50_000_000L),
                        eq(50_000_000_000L),
                        eq("SYSTEM:TWAP_AUTO"),
                        any(String.class));
    }

    private InstrumentResponse delivery(String symbol, InstrumentStatus status) {
        return response(
                symbol,
                InstrumentType.DELIVERY,
                ContractType.LINEAR_DELIVERY,
                null,
                null,
                null,
                status);
    }

    private InstrumentResponse option(String symbol, InstrumentStatus status) {
        return response(
                symbol,
                InstrumentType.OPTION,
                ContractType.VANILLA_OPTION,
                "1",
                50_000_000_000L,
                OptionType.CALL,
                status);
    }

    private InstrumentResponse response(
            String symbol,
            InstrumentType instrumentType,
            ContractType contractType,
            String underlyingInstrumentId,
            Long strikePriceUnits,
            OptionType optionType,
            InstrumentStatus status) {
        Instant now = Instant.parse("2026-03-27T08:05:00Z");
        return new InstrumentResponse(
                1,
                3,
                1,
                1,
                1,
                symbol,
                2L,
                instrumentType,
                contractType,
                "BTC",
                "USDT",
                "USDT",
                1_000_000L,
                "USDT",
                10_000_000L,
                100_000L,
                1L,
                100_000L,
                500_000_000L,
                1_000_000_000_000_000L,
                10_000L,
                1,
                3,
                List.of("LIMIT"),
                List.of("GTC", "IOC"),
                true,
                true,
                false,
                100_000_000L,
                10_000L,
                5_000L,
                200L,
                500L,
                500_000_000_000_000L,
                300_000L,
                25_000_000_000_000L,
                0,
                0L,
                0L,
                0L,
                1_000_000_000_000L,
                2,
                Instant.parse("2026-03-27T08:00:00Z"),
                Instant.parse("2026-03-27T08:05:00Z"),
                underlyingInstrumentId,
                underlyingInstrumentId == null ? null : com.surprising.product.api.ProductLine.SPOT,
                strikePriceUnits,
                optionType,
                optionType == null ? null : OptionExerciseStyle.EUROPEAN,
                ContractSettlementMethod.CASH,
                status,
                now.minusSeconds(600),
                now.minusSeconds(600),
                now,
                List.of(),
                List.of());
    }
}
