package com.surprising.trading.order.service;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.config.TradingOrderProperties;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/** Low-rate control-plane reconciliation on the scheduler, never on user order ingress. */
@Service
public class InstrumentCoreSyncService {
    private final InstrumentSnapshotCache cache;
    private final OrderAeronGateway gateway;
    private final ProductLine line;
    private final TradingOrderProperties properties;
    private final ConcurrentHashMap<String, Attempt> attempts = new ConcurrentHashMap<>();

    private record Attempt(
            long lastChangeId,
            CoreOrderProtection protection,
            RegisterInstrumentCommand configuration,
            UUID commandId,
            boolean outcomeUnknown,
            boolean applied,
            long retryAfterNanos,
            String error) {}

    public record SyncState(
            String productLine,
            String instrumentId,
            String state,
            String error,
            long appliedChangeId) {}

    public InstrumentCoreSyncService(
            InstrumentSnapshotCache cache,
            OrderAeronGateway gateway,
            TradingOrderProperties properties) {
        this.cache = cache;
        this.gateway = gateway;
        this.line = properties.getProductLine();
        this.properties = properties;
    }

    private final java.util.concurrent.atomic.AtomicBoolean reconciling =
            new java.util.concurrent.atomic.AtomicBoolean();

    public void reconcile() {
        if (!cache.initialized(line) || !reconciling.compareAndSet(false, true)) return;
        try {
            long now = System.nanoTime();
            CoreOrderProtection protection = properties.getRisk().protection();
            for (var value : cache.current(line)) {
                var attempt = attempts.get(Integer.toString(value.instrumentId()));
                if (attempt != null
                        && attempt.lastChangeId() == value.lastChangeId()
                        && Objects.equals(attempt.protection(), protection)
                        && (attempt.applied() || now < attempt.retryAfterNanos())) continue;
                RegisterInstrumentCommand configuration;
                try {
                    configuration = command(value, protection);
                } catch (RuntimeException failure) {
                    if (attempt != null
                            && attempt.configuration() == null
                            && now < attempt.retryAfterNanos()) continue;
                    attempts.put(
                            Integer.toString(value.instrumentId()),
                            new Attempt(
                                    value.lastChangeId(),
                                    protection,
                                    null,
                                    null,
                                    false,
                                    false,
                                    now + java.util.concurrent.TimeUnit.SECONDS.toNanos(5),
                                    error(failure)));
                    continue;
                }
                if (attempt != null
                        && configuration.equals(attempt.configuration())
                        && (attempt.applied() || now < attempt.retryAfterNanos())) {
                    attempts.put(
                            configuration.instrumentId(),
                            new Attempt(
                                    value.lastChangeId(),
                                    protection,
                                    configuration,
                                    attempt.commandId(),
                                    attempt.outcomeUnknown(),
                                    attempt.applied(),
                                    attempt.retryAfterNanos(),
                                    attempt.error()));
                    continue;
                }
                applyConfiguration(value.lastChangeId(), protection, configuration, attempt);
            }
        } finally {
            reconciling.set(false);
        }
    }

    private void applyConfiguration(
            long lastChangeId,
            CoreOrderProtection protection,
            RegisterInstrumentCommand configuration,
            Attempt previous) {
        String error = null;
        UUID id =
                previous != null
                                && configuration.equals(previous.configuration())
                                && previous.outcomeUnknown()
                        ? previous.commandId()
                        : UUID.randomUUID();
        boolean outcomeUnknown = false;
        boolean applied = false;
        try {
            var outcome =
                    gateway.commandOutcome(
                            CoreMessageType.REGISTER_INSTRUMENT,
                            id,
                            0,
                            TradingCommandCodec.encodeRegisterInstrument(configuration, line));
            if (outcome instanceof CoreCommandOutcome.Terminal terminal) {
                applied = terminal.response().commandStatus() == ResponseStatus.APPLIED;
                if (!applied) error = terminal.response().resultCode().name();
            } else if (outcome instanceof CoreCommandOutcome.ResultUnknown) {
                outcomeUnknown = true;
                error = "COMMAND_OUTCOME_UNKNOWN";
            } else if (outcome instanceof CoreCommandOutcome.NotAccepted notAccepted) {
                error = notAccepted.reason().name();
            }
        } catch (RuntimeException failure) {
            outcomeUnknown = true;
            error = error(failure);
        }
        attempts.put(
                configuration.instrumentId(),
                new Attempt(
                        lastChangeId,
                        protection,
                        configuration,
                        id,
                        outcomeUnknown,
                        applied,
                        System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5),
                        error));
    }

    public SyncState state(String instrumentId, ProductLine requestedLine) {
        Guards.rejectIf(requestedLine != line, "product line mismatch");
        var instrument =
                cache.current(
                                line,
                                com.surprising.product.api.utils.InstrumentIds.parse(instrumentId))
                        .orElse(null);
        Guards.requireNonNull(instrument, "instrument not found in configuration cache");
        var attempt = attempts.get(Integer.toString(instrument.instrumentId()));
        RegisterInstrumentCommand configuration;
        try {
            configuration = command(instrument);
        } catch (RuntimeException failure) {
            return new SyncState(
                    line.name(),
                    Integer.toString(instrument.instrumentId()),
                    "BLOCKED",
                    error(failure),
                    0);
        }
        boolean currentAttempt = attempt != null && configuration.equals(attempt.configuration());
        boolean applied = currentAttempt && attempt.applied();
        return new SyncState(
                line.name(),
                Integer.toString(instrument.instrumentId()),
                applied
                        ? "APPLIED"
                        : currentAttempt && attempt.error() != null ? "BLOCKED" : "PENDING",
                currentAttempt ? attempt.error() : null,
                applied ? instrument.lastChangeId() : 0);
    }

    RegisterInstrumentCommand command(InstrumentResponse value) {
        return command(value, properties.getRisk().protection());
    }

    private static boolean isInverseOption(InstrumentResponse value) {
        return value.contractType().isOption()
                && value.settleAsset() != null
                && value.baseAsset() != null
                && value.settleAsset().equalsIgnoreCase(value.baseAsset())
                && !value.settleAsset().equalsIgnoreCase(value.quoteAsset());
    }

    private RegisterInstrumentCommand command(
            InstrumentResponse value, CoreOrderProtection protection) {
        long settleScale =
                (value.contractType().isInverse() || isInverseOption(value))
                        ? cache.scale(line, value.settleAsset())
                                .orElseThrow(() ->
                                        new IllegalStateException(
                                                "settlement asset scale is missing"))
                        : 1L;
        return command(
                value, settleScale, value.contractType() == ContractType.SPOT ? null : protection);
    }

    private static RegisterInstrumentCommand command(
            InstrumentResponse value, long settleScale, CoreOrderProtection protection) {
        boolean option = value.contractType().isOption();
        long strike =
                option && value.strikePriceUnits() != null
                        ? value.strikePriceUnits() / value.priceTickUnits()
                        : 0;
        Guards.rejectIf(
                option
                        && value.strikePriceUnits() != null
                        && value.strikePriceUnits() % value.priceTickUnits() != 0,
                "strike price does not align with tick size");
        int supportedOrderTypes = 0;
        if (value.supportedOrderTypes() != null) {
            for (String orderType : value.supportedOrderTypes()) {
                if ("LIMIT".equals(orderType))
                    supportedOrderTypes |= 1 << (CoreOrderType.LIMIT.wireCode() - 1);
                if ("MARKET".equals(orderType))
                    supportedOrderTypes |= 1 << (CoreOrderType.MARKET.wireCode() - 1);
            }
        }
        int supportedTimeInForce = 0;
        if (value.supportedTimeInForce() != null) {
            for (String timeInForce : value.supportedTimeInForce()) {
                for (CoreTimeInForce supported : CoreTimeInForce.values()) {
                    if (supported.name().equals(timeInForce)) {
                        supportedTimeInForce |= 1 << (supported.wireCode() - 1);
                    }
                }
            }
        }
        CoreInstrumentRiskLimits riskLimits =
                value.contractType() == ContractType.SPOT
                        ? null
                        : new CoreInstrumentRiskLimits(
                                value.initialMarginRatePpm(),
                                option ? 0 : value.maxLeveragePpm(),
                                value.maxPositionNotionalUnits(),
                                value.userOpenInterestLimitRatePpm(),
                                value.userOpenInterestLimitFloorUnits(),
                                value.riskLimitBrackets().stream()
                                        .map(b ->
                                                new CoreRiskLimitBracket(
                                                        b.notionalCapUnits(),
                                                        option ? 0 : b.maxLeveragePpm(),
                                                        b.initialMarginRatePpm(),
                                                        b.maintenanceMarginRatePpm(),
                                                        option ? b.optionMarginFactorPpm() : 0))
                                        .toList());
        return new RegisterInstrumentCommand(
                Integer.toString(value.instrumentId()),
                value.baseAsset(),
                value.quoteAsset(),
                value.settleAsset(),
                value.notionalMultiplierUnits(),
                value.contractType().isInverse() ? value.priceTickUnits() : 1L,
                settleScale,
                riskLimits,
                value.makerFeeRatePpm(),
                value.takerFeeRatePpm(),
                (value.contractType().isDelivery() || option) && value.expiryTime() != null
                        ? value.expiryTime().toEpochMilli()
                        : 0,
                option && value.optionType() != null ? value.optionType().ordinal() : -1,
                strike,
                value.status().ordinal(),
                value.marketOrderEnabled(),
                value.postOnlyEnabled(),
                value.reduceOnlyEnabled(),
                supportedOrderTypes,
                supportedTimeInForce,
                value.contractType() == ContractType.SPOT ? value.quantityStepUnits() : 1L,
                value.contractType() == ContractType.SPOT ? null : protection);
    }

    private static String error(RuntimeException failure) {
        return failure.getMessage() == null
                ? failure.getClass().getSimpleName()
                : failure.getMessage();
    }
}
