package com.surprising.funding.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.aeron.protocol.CoreFundingProgressCodec;
import com.surprising.aeron.protocol.CoreMessageType;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.CoreResponse;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.funding.api.model.FundingApiModels.FundingRateResponse;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.model.FundingProviderModels.FundingRateInput;
import com.surprising.funding.provider.repository.FundingLeaseRepository;
import com.surprising.funding.provider.repository.FundingPaymentRepository;
import com.surprising.funding.provider.repository.FundingRateInputRepository;
import com.surprising.funding.provider.repository.FundingRateRepository;
import com.surprising.funding.provider.repository.FundingSequenceRepository;
import com.surprising.funding.provider.repository.FundingSettlementProjectionRepository;
import com.surprising.funding.provider.repository.FundingSettlementRateRepository;
import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.consumer.LatestMarkPriceCache;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;

class FundingServiceTest {

    @Test
    void replayedPredictionForCompletedWindowCannotPublishAnotherFinalOrCommand() {
        var fixture = new Fixture(new FundingProperties());
        var time = Instant.now().minusSeconds(1);
        var replayed =
                new FundingRateResponse("1", 123, 999, 999, 0, time, 8, "PREDICTED", Instant.now());
        fixture.cache.update(replayed);
        when(fixture.aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(
                                                time.toEpochMilli(), true, 0, 0))));
        var cycle = fixture.service.settleDueRates();
        assertThat(cycle.failedRates()).isZero();
        assertThat(cycle.pages()).isZero();
        verify(fixture.aeron, never()).commandWithResponse(any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(
                fixture.rateRepository, fixture.settlementRepository);
        assertThat(fixture.cache.duePredictions(Instant.now())).isEmpty();
    }

    @Test
    void latestSettlementReadsCommittedProjectionWithoutReservingOrCallingCore() {
        var fixture = new Fixture(new FundingProperties());
        var result =
                mock(
                        com.surprising.funding.api.model.FundingApiModels.FundingSettlementResponse
                                .class);
        when(fixture.settlementProjection.latestCore("1"))
                .thenReturn(java.util.Optional.of(result));
        assertThat(fixture.service.latestSettlement(" 1 ")).isSameAs(result);
        org.mockito.Mockito.verifyNoInteractions(fixture.settlementRepository, fixture.aeron);
    }

    @Test
    void staleMarkCannotFreezeRateOrSubmitFundingPage() {
        var fixture = new Fixture(new FundingProperties());
        var due =
                new FundingRateResponse(
                        "1",
                        10,
                        100,
                        90,
                        10,
                        Instant.now().minusSeconds(1),
                        8,
                        "PREDICTED",
                        Instant.now());
        fixture.cache.update(due);
        when(fixture.markPriceCache.fresh(any(), any())).thenReturn(java.util.Optional.empty());
        var cycle = fixture.service.settleDueRates();
        assertThat(cycle.failedRates()).isEqualTo(1);
        assertThat(cycle.pages()).isZero();
        org.mockito.Mockito.verifyNoInteractions(fixture.settlementRepository);
        verify(fixture.aeron, never()).commandWithResponse(any(), any(), any());
    }

    @Test
    void invalidSettlementIdentityCannotFreezeOrSubmitEvenWithFreshMark() {
        var fixture = new Fixture(new FundingProperties());
        fixture.cache.update(
                new FundingRateResponse(
                        "1", 10, 100, 90, 10, Instant.EPOCH, 8, "PREDICTED", Instant.now()));
        var cycle = fixture.service.settleDueRates();
        assertThat(cycle.failedRates()).isEqualTo(1);
        assertThat(cycle.pages()).isZero();
        org.mockito.Mockito.verifyNoInteractions(fixture.settlementRepository);
        verify(fixture.aeron, never()).commandWithResponse(any(), any(), any());
    }

    @Test
    void resumedSettlementUsesFrozenRateInsteadOfNewerReplayedPrediction() {
        var fixture = new Fixture(new FundingProperties());
        var time = Instant.now().minusSeconds(1);
        var newer =
                new FundingRateResponse("1", 123, 999, 999, 0, time, 8, "PREDICTED", Instant.now());
        var frozen =
                new FundingRateResponse("1", 100, 10, 10, 0, time, 8, "PREDICTED", Instant.now());
        fixture.cache.update(newer);
        when(fixture.settlementRepository.reserve(newer, newer.fundingTime().toEpochMilli()))
                .thenReturn(frozen);
        when(fixture.aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                .thenReturn(progress(time.toEpochMilli(), 5));
        when(fixture.aeron.commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                1,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(
                                                time.toEpochMilli(), true, 0, 1))));
        assertThat(fixture.service.settleDueRates().settledRates()).isEqualTo(1);
        var bytes = ArgumentCaptor.forClass(byte[].class);
        verify(fixture.aeron)
                .commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), bytes.capture());
        var command = TradingCommandCodec.decodeApplyFunding(bytes.getValue());
        assertThat(command.fundingRatePpm()).isEqualTo(10);
        assertThat(command.cursorUserId()).isEqualTo(5);
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void startsNextIntervalAfterEarlierCoreSettlementCompleted() {
        var fixture = new Fixture(new FundingProperties());
        Instant fundingTime = Instant.now().minusSeconds(1);
        var due =
                new FundingRateResponse(
                        "1", 11, 100, 90, 10, fundingTime, 8, "PREDICTED", Instant.now());
        fixture.cache.update(due);
        long settlementId = fundingTime.toEpochMilli();
        when(fixture.settlementRepository.reserve(due, due.fundingTime().toEpochMilli()))
                .thenReturn(due);
        when(fixture.aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(
                                                settlementId - 3_600_000L, true, 0, 1))));
        when(fixture.aeron.commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                2,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(settlementId, true, 0, 1))));

        var cycle = fixture.service.settleDueRates();

        assertThat(cycle.failedRates()).isZero();
        verify(fixture.aeron).commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any());
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void publishesPredictedFundingDirectlyToKafka() {
        FundingProperties properties = new FundingProperties();
        Fixture fixture = new Fixture(properties);
        when(fixture.rateInputRepository.find(properties.getCalculation().getMaxMarkAge()))
                .thenReturn(List.of(rateInput()));
        when(fixture.sequenceRepository.next("1")).thenReturn(11L);

        fixture.service.publishRates();

        ArgumentCaptor<PerpFundingRateEvent> event =
                ArgumentCaptor.forClass(PerpFundingRateEvent.class);
        verify(fixture.kafka)
                .send(eq(properties.getKafka().getFundingRateTopic()), eq("1"), event.capture());
        assertThat(event.getValue().fundingRate()).isEqualByComparingTo("0.000110");
        assertThat(fixture.service.latestRate("1").status()).isEqualTo("PREDICTED");
    }

    @Test
    void submitsOneDeterministicAeronCommandForDueRate() {
        FundingProperties properties = new FundingProperties();
        Fixture fixture = new Fixture(properties);
        Instant fundingTime = Instant.parse("2026-08-13T12:00:00Z");
        FundingRateResponse due =
                new FundingRateResponse(
                        "1", 11, 100, 90, 10, fundingTime, 8, "PREDICTED", Instant.now());
        fixture.cache.update(due);
        when(fixture.settlementRepository.reserve(due, due.fundingTime().toEpochMilli()))
                .thenReturn(due);
        when(fixture.aeron.commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                1,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(
                                                fundingTime.toEpochMilli(), true, 0, 0))));

        fixture.service.settleDueRates();

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(fixture.aeron)
                .commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), payload.capture());
        assertThat(TradingCommandCodec.decodeApplyFunding(payload.getValue()))
                .isEqualTo(new ApplyFundingCommand(fundingTime.toEpochMilli(), "1", 100));
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void resumesFundingFromCoreCursorAndSavesAfterFinalChunk() {
        FundingProperties properties = new FundingProperties();
        Fixture fixture = new Fixture(properties);
        Instant fundingTime = Instant.parse("2026-08-13T12:00:00Z");
        FundingRateResponse due =
                new FundingRateResponse(
                        "1", 11, 100, 90, 10, fundingTime, 8, "PREDICTED", Instant.now());
        fixture.cache.update(due);
        long settlementId = fundingTime.toEpochMilli();
        when(fixture.settlementRepository.reserve(due, due.fundingTime().toEpochMilli()))
                .thenReturn(due);
        when(fixture.aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(settlementId, false, 42, 0))));
        when(fixture.aeron.commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                1,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(settlementId, true, 0, 3))));

        fixture.service.settleDueRates();

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(fixture.aeron)
                .commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), payload.capture());
        assertThat(TradingCommandCodec.decodeApplyFunding(payload.getValue()).cursorUserId())
                .isEqualTo(42);
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void boundsFundingPagesPerRun() {
        FundingProperties properties = new FundingProperties();
        properties.getSettlement().setMaxPagesPerRun(2);
        Fixture fixture = new Fixture(properties);
        Instant fundingTime = Instant.parse("2026-08-13T12:00:00Z");
        FundingRateResponse due =
                new FundingRateResponse(
                        "1", 11, 100, 90, 10, fundingTime, 8, "PREDICTED", Instant.now());
        fixture.cache.update(due);
        long settlementId = fundingTime.toEpochMilli();
        when(fixture.settlementRepository.reserve(due, due.fundingTime().toEpochMilli()))
                .thenReturn(due);
        when(fixture.aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                .thenReturn(
                        new CoreResponse(
                                ResponseStatus.OK,
                                0,
                                CoreFundingProgressCodec.encode(
                                        new CoreFundingProgressView(settlementId, false, 0, 0))));
        when(fixture.aeron.commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any()))
                .thenReturn(
                        progress(settlementId, 10),
                        progress(settlementId, 20),
                        progress(settlementId, 30));

        fixture.service.settleDueRates();

        verify(fixture.aeron, times(2))
                .commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any());
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void rejectsWrongProductLine() {
        FundingProperties properties = new FundingProperties();
        properties.getKafka().setProductLine(ProductLine.SPOT);

        assertThatThrownBy(() -> new Fixture(properties))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("funding provider requires a funding ProductLine");
    }

    @Test
    void keepsDueRateWhenAeronFailsSoSameCommandCanRetry() {
        FundingProperties properties = new FundingProperties();
        Fixture fixture = new Fixture(properties);
        Instant fundingTime = Instant.now().minusSeconds(1);
        FundingRateResponse due =
                new FundingRateResponse(
                        "1", 11, 100, 90, 10, fundingTime, 8, "PREDICTED", Instant.now());
        fixture.cache.update(due);
        when(fixture.settlementRepository.reserve(due, due.fundingTime().toEpochMilli()))
                .thenReturn(due);
        doThrow(new IllegalStateException("cluster unavailable"))
                .when(fixture.aeron)
                .commandWithResponse(eq(CoreMessageType.APPLY_FUNDING), any(), any());

        fixture.service.settleDueRates();

        assertThat(fixture.service.latestRate("1")).isEqualTo(due);
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
    }

    @Test
    void doesNotSettleWhenDisabled() {
        FundingProperties properties = new FundingProperties();
        properties.getSettlement().setEnabled(false);
        Fixture fixture = new Fixture(properties);

        fixture.service.settleDueRates();

        verify(fixture.aeron, never()).commandWithResponse(any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(
            value =
                    com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance.Mode
                            .class,
            names = {"SETTLEMENT", "CLOSED"})
    void clearanceSuppressesNewFundingWithoutClaimingPayment(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance.Mode mode) {
        var fixture = new Fixture(new FundingProperties());
        var due =
                new FundingRateResponse(
                        "1",
                        11,
                        100,
                        90,
                        10,
                        Instant.now().minusSeconds(1),
                        8,
                        "PREDICTED",
                        Instant.now());
        fixture.cache.update(due);
        when(fixture.aeron.query(eq(CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY), any(), any()))
                .thenReturn(
                        maintenance(
                                new com.surprising.aeron.protocol.CoreProtocolModels
                                        .CoreInstrumentMaintenance(7, mode, 100)));
        assertThat(fixture.service.settleDueRates().failedRates()).isZero();
        verify(fixture.settlementRepository, never())
                .reserve(any(), org.mockito.ArgumentMatchers.anyLong());
        verify(fixture.aeron, never()).commandWithResponse(any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(fixture.rateRepository);
        assertThat(fixture.cache.duePredictions(Instant.now()))
                .hasSize(
                        mode
                                        == com.surprising.aeron.protocol.CoreProtocolModels
                                                .CoreInstrumentMaintenance.Mode.CLOSED
                                ? 0
                                : 1);
    }

    private static CoreResponse maintenance(
            com.surprising.aeron.protocol.CoreProtocolModels.CoreInstrumentMaintenance gate) {
        return new CoreResponse(
                ResponseStatus.OK,
                0,
                com.surprising.aeron.protocol.CoreMaintenanceCodec.encodePage(
                        new com.surprising.aeron.protocol.CoreMaintenanceCodec.Page(
                                gate, List.of(), false)));
    }

    private static FundingRateInput rateInput() {
        return new FundingRateInput("1", 0, 100, 10, -3_750, 3_750, 8, Instant.now());
    }

    private static CoreResponse progress(long settlementId, long cursor) {
        return new CoreResponse(
                ResponseStatus.APPLIED,
                1,
                CoreFundingProgressCodec.encode(
                        new CoreFundingProgressView(settlementId, false, cursor, 1)));
    }

    private static final class Fixture {
        private final FundingLeaseRepository leaseRepository = mock(FundingLeaseRepository.class);
        private final FundingSequenceRepository sequenceRepository =
                mock(FundingSequenceRepository.class);
        private final FundingRateInputRepository rateInputRepository =
                mock(FundingRateInputRepository.class);
        private final FundingRateRepository rateRepository = mock(FundingRateRepository.class);
        private final FundingSettlementRateRepository settlementRepository =
                mock(FundingSettlementRateRepository.class);
        private final FundingSettlementProjectionRepository settlementProjection =
                mock(FundingSettlementProjectionRepository.class);
        private final LatestMarkPriceCache markPriceCache = mock(LatestMarkPriceCache.class);
        private final FundingPaymentRepository paymentRepository =
                mock(FundingPaymentRepository.class);
        private final FundingAeronGateway aeron = mock(FundingAeronGateway.class);

        @SuppressWarnings("unchecked")
        private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);

        private final LatestFundingRateCache cache;
        private final FundingService service;

        private Fixture(FundingProperties properties) {
            when(leaseRepository.acquire(any(), any(), any())).thenReturn(true);
            when(aeron.query(eq(CoreMessageType.INSTRUMENT_MAINTENANCE_QUERY), any(), any()))
                    .thenReturn(
                            maintenance(
                                    com.surprising.aeron.protocol.CoreProtocolModels
                                            .CoreInstrumentMaintenance.TRADING));
            when(aeron.query(eq(CoreMessageType.FUNDING_PROGRESS_QUERY), any(), any()))
                    .thenReturn(
                            new CoreResponse(
                                    ResponseStatus.OK,
                                    0,
                                    CoreFundingProgressCodec.encode(
                                            new CoreFundingProgressView(0, false, 0, 0))));
            cache = new LatestFundingRateCache(properties);
            when(markPriceCache.fresh(any(), any()))
                    .thenReturn(java.util.Optional.of(mock(MarkPriceEvent.class)));
            service =
                    new FundingService(
                            properties,
                            leaseRepository,
                            sequenceRepository,
                            rateInputRepository,
                            rateRepository,
                            settlementRepository,
                            paymentRepository,
                            cache,
                            kafka,
                            aeron,
                            settlementProjection,
                            markPriceCache);
        }
    }
}
