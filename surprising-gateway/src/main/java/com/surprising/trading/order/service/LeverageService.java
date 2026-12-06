package com.surprising.trading.order.service;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.ValkeyUserQueries;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.trading.api.model.GatewayTradingModels.*;
import com.surprising.trading.api.model.TradingApiModels.MarginMode;
import com.surprising.trading.api.utils.Guards;
import com.surprising.trading.order.model.OrderDomainModels.InstrumentRule;
import com.surprising.trading.order.repository.OrderLeverageMath;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class LeverageService {
    private static final long MIN_LEVERAGE_PPM = 1_000_000L;
    private final InstrumentSnapshotRuleLookup instrumentRuleLookup;
    private final OrderAeronGateway aeron;
    private final ValkeyUserQueries realtimeQueries;

    @org.springframework.beans.factory.annotation.Autowired
    public LeverageService(
            InstrumentSnapshotRuleLookup instrumentRuleLookup,
            OrderAeronGateway aeron,
            ValkeyUserQueries realtimeQueries) {
        this.instrumentRuleLookup = instrumentRuleLookup;
        this.aeron = aeron;
        this.realtimeQueries = realtimeQueries;
    }

    public LeverageSettingResponse set(LeverageSettingRequest request) {
        Guards.requireNonNull(request, "leverage setting request is required");
        Guards.rejectIf(request.userId() <= 0, "userId must be positive");
        String instrumentId = normalizeSymbol(request.instrumentId());
        MarginMode marginMode = MarginMode.defaultIfNull(request.marginMode());
        InstrumentRule rule = tradingRule(instrumentId);
        ProductLine productLine = productLine(rule, request.productLine());
        Guards.rejectIf(
                request.leveragePpm() < MIN_LEVERAGE_PPM, "leveragePpm must be at least 1x");
        Guards.rejectIf(
                request.leveragePpm() > rule.maxLeveragePpm(),
                "leveragePpm exceeds instrument max leverage");
        Instant updatedAt = Instant.now();
        // A rejected attempt must not poison a later retry after open exposure has been cleared.
        UUID commandId = UUID.randomUUID();
        aeron.command(
                CoreMessageType.UPDATE_LEVERAGE,
                commandId,
                request.userId(),
                TradingCommandCodec.encodeUpdateLeverage(
                        new UpdateLeverageCommand(
                                instrumentId,
                                CoreMarginMode.valueOf(marginMode.name()),
                                request.leveragePpm(),
                                request.repriceCrossMargin())));
        return new LeverageSettingResponse(
                request.userId(),
                productLine,
                instrumentId,
                marginMode,
                request.leveragePpm(),
                rule.maxLeveragePpm(),
                OrderLeverageMath.initialMarginRateFromLeveragePpm(request.leveragePpm()),
                "USER",
                updatedAt);
    }

    public LeverageSettingResponse get(long userId, String instrumentId, MarginMode marginMode) {
        return get(userId, instrumentId, marginMode, null);
    }

    public LeverageSettingResponse get(
            long userId, String instrumentId, MarginMode marginMode, ProductLine productLine) {
        Guards.rejectIf(userId <= 0, "userId must be positive");
        String normalizedSymbol = normalizeSymbol(instrumentId);
        MarginMode normalizedMarginMode = MarginMode.defaultIfNull(marginMode);
        InstrumentRule rule =
                instrumentRuleLookup
                        .currentRule(normalizedSymbol)
                        .orElseThrow(() ->
                                new IllegalStateException(
                                        "instrument not found: " + normalizedSymbol));
        ProductLine resolvedProductLine = productLine(rule, productLine);
        Guards.rejectStateIf(
                !"TRADING".equals(rule.status())
                        && !(resolvedProductLine.isDeliveryProduct()
                                && ("SETTLING".equals(rule.status())
                                        || "CLOSED".equals(rule.status()))),
                () -> "instrument is not trading: " + normalizedSymbol);
        var account = realtimeQueries.require(resolvedProductLine, userId, null).account();
        if (account == null
                || account.productLine() != resolvedProductLine
                || account.userId() != userId) {
            throw new ReadViewUnavailableException("READ_VIEW_ACCOUNT_UNAVAILABLE");
        }
        var configured =
                account.leverages().stream()
                        .filter(value ->
                                value.instrumentId().equals(normalizedSymbol)
                                        && value.marginMode()
                                                == CoreMarginMode.valueOf(
                                                        normalizedMarginMode.name()))
                        .findFirst()
                        .orElse(null);
        return configured == null
                ? instrumentDefault(
                        userId, resolvedProductLine, normalizedSymbol, normalizedMarginMode, rule)
                : new LeverageSettingResponse(
                        userId,
                        resolvedProductLine,
                        normalizedSymbol,
                        normalizedMarginMode,
                        configured.leveragePpm(),
                        rule.maxLeveragePpm(),
                        OrderLeverageMath.initialMarginRateFromLeveragePpm(
                                configured.leveragePpm()),
                        "USER",
                        Instant.EPOCH);
    }

    private InstrumentRule tradingRule(String instrumentId) {
        InstrumentRule rule =
                instrumentRuleLookup
                        .currentRule(instrumentId)
                        .orElseThrow(() ->
                                new IllegalStateException("instrument not found: " + instrumentId));
        Guards.rejectStateIf(
                !"TRADING".equals(rule.status()),
                () -> "instrument is not trading: " + instrumentId);
        return rule;
    }

    private ProductLine productLine(InstrumentRule rule, ProductLine requestedProductLine) {
        ProductLine instrumentProductLine =
                ProductLine.requireContractTypeCode(rule.contractType().name());
        Guards.rejectIf(
                requestedProductLine != null && requestedProductLine != instrumentProductLine,
                "productLine does not match instrument contractType");
        return instrumentProductLine;
    }

    /** 快照中没有用户覆盖时使用当前 Instrument 规则计算默认杠杆。 */
    private LeverageSettingResponse instrumentDefault(
            long userId,
            ProductLine productLine,
            String instrumentId,
            MarginMode marginMode,
            InstrumentRule rule) {
        long leveragePpm =
                Math.min(
                        OrderLeverageMath.leveragePpmFromInitialMarginRate(
                                rule.initialMarginRatePpm()),
                        rule.maxLeveragePpm());
        long effectiveRate =
                Math.max(
                        rule.initialMarginRatePpm(),
                        OrderLeverageMath.initialMarginRateFromLeveragePpm(leveragePpm));
        return new LeverageSettingResponse(
                userId,
                productLine,
                instrumentId,
                marginMode,
                leveragePpm,
                rule.maxLeveragePpm(),
                effectiveRate,
                "INSTRUMENT_DEFAULT",
                Instant.EPOCH);
    }

    private String normalizeSymbol(String instrumentId) {
        Guards.requireNonBlank(instrumentId, "instrumentId is required");
        String normalized = instrumentId.trim().toUpperCase();
        Guards.rejectIf(
                !com.surprising.product.api.utils.InstrumentIds.valid(normalized),
                () -> "invalid instrumentId: " + instrumentId);
        return normalized;
    }
}
