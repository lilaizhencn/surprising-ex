package com.surprising.adl.provider.service;

import com.surprising.adl.api.model.*;
import com.surprising.adl.api.model.AdlModels.*;
import com.surprising.adl.provider.config.AdlProperties;
import com.surprising.adl.provider.model.*;
import com.surprising.adl.provider.repository.AdlEventRepository;
import com.surprising.aeron.client.AeronLifecycleRetry;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.TradingCommandCodec;
import com.surprising.trading.api.model.TradingApiModels.PositionSide;
import com.surprising.trading.api.utils.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class AdlService {
    private final AdlProperties properties;
    private final AdlAeronGateway aeron;
    private final AdlEventRepository events;
    private final AeronLifecycleRetry lifecycleRetry = AeronLifecycleRetry.shared();

    public AdlService(AdlProperties properties, AdlAeronGateway aeron, AdlEventRepository events) {
        this.properties = properties;
        this.aeron = aeron;
        this.events = events;
    }

    private final java.util.concurrent.atomic.AtomicBoolean running =
            new java.util.concurrent.atomic.AtomicBoolean();

    public AdlCycle processResidualDeficits() {
        if (!running.compareAndSet(false, true)) return AdlCycle.disabled();
        try {
            return lifecycleRetry.execute(this::processResidualDeficitsInternal);
        } finally {
            running.set(false);
        }
    }

    private AdlCycle processResidualDeficitsInternal() {
        if (!properties.getScanner().isEnabled()) return AdlCycle.disabled();
        CoreLiquidationWorkView work =
                aeron.resolutionWork(
                        CoreLiquidationWorkView.Purpose.ADL,
                        0,
                        properties.getScanner().getBatchSize(),
                        1_048_576);
        requireOwnedWork(work);
        int executed = 0;
        for (CoreLiquidationWorkView.Resolution resolution : work.resolutions()) {
            executed +=
                    process(
                            new CoreAdlLiquidationProjection(
                                    resolution.liquidationId(),
                                    resolution.userId(),
                                    resolution.instrumentId(),
                                    resolution.asset(),
                                    resolution.signedQuantitySteps(),
                                    resolution.deficitUnits()));
        }
        return new AdlCycle(true, work.resolutions().size(), executed);
    }

    private void requireOwnedWork(CoreLiquidationWorkView work) {
        Guards.rejectStateIf(
                work.productLine() != properties.getProductLine(),
                "Core ADL work ProductLine mismatch");
        if (!work.actions().isEmpty()
                || work.resolutions().stream()
                        .anyMatch(
                                value -> value.purpose() != CoreLiquidationWorkView.Purpose.ADL)) {
            throw new IllegalStateException("Core ADL authority mismatch");
        }
    }

    private int process(CoreAdlLiquidationProjection liquidation) {
        long remaining = liquidation.deficitUnits();
        int max = Math.max(1, properties.getScanner().getMaxDeleveragesPerDeficit());
        int candidateLimit =
                Math.min(1000, max * Math.max(1, properties.getScanner().getCandidateMultiplier()));
        int executed = 0;
        for (CoreAdlCandidateView candidate :
                aeron.candidates(liquidation.asset(), candidateLimit)) {
            if (remaining <= 0 || executed >= max) break;
            if (!candidate.instrumentId().equals(liquidation.instrumentId())
                    || candidate.userId() == liquidation.userId()
                    || Long.signum(candidate.signedQuantitySteps())
                            == Long.signum(liquidation.signedQuantitySteps())) {
                continue;
            }
            long closeSteps =
                    AdlMath.closeStepsForCover(
                            remaining,
                            Math.absExact(candidate.signedQuantitySteps()),
                            candidate.unrealizedProfitUnits());
            long realized =
                    AdlMath.proportionalUnits(
                            candidate.unrealizedProfitUnits(),
                            closeSteps,
                            Math.absExact(candidate.signedQuantitySteps()));
            long covered = Math.min(remaining, realized);
            if (closeSteps <= 0 || covered <= 0) continue;
            UUID commandId =
                    UUID.nameUUIDFromBytes(
                            (properties.getProductLine()
                                            + ":ADL:"
                                            + liquidation.liquidationId()
                                            + ':'
                                            + candidate.userId()
                                            + ':'
                                            + candidate.instrumentId()
                                            + ':'
                                            + candidate.markPriceSequence()
                                            + ':'
                                            + closeSteps)
                                    .getBytes(StandardCharsets.UTF_8));
            aeron.execute(
                    commandId,
                    TradingCommandCodec.encodeExecuteAdl(
                            new ExecuteAdlCommand(
                                    liquidation.liquidationId(),
                                    candidate.userId(),
                                    candidate.instrumentId(),
                                    candidate.marginMode(),
                                    candidate.positionSide(),
                                    candidate.signedQuantitySteps(),
                                    candidate.entryPriceTicks(),
                                    candidate.markPriceSequence(),
                                    closeSteps,
                                    covered)));
            remaining = Math.subtractExact(remaining, covered);
            executed++;
        }
        return executed;
    }

    public AdlQueueQueryResponse queue(String asset, int limit) {
        return queue(asset, limit, null, null);
    }

    public AdlQueueQueryResponse queue(String asset, int limit, String cursor, String sort) {
        Guards.rejectIf(
                Guards.hasText(sort) && !"priorityScorePpm.desc".equals(sort.trim()),
                () -> "unsupported sort: " + sort);
        int safeLimit = normalizeLimit(limit);
        CoreAdlCandidateView after = decodeCursor(cursor);
        List<CoreAdlCandidateView> fetched =
                aeron.candidates(normalizeAsset(asset), 1000).stream()
                        .filter(value -> after == null || isAfter(value, after))
                        .limit(safeLimit + 1L)
                        .toList();
        boolean hasMore = fetched.size() > safeLimit;
        List<CoreAdlCandidateView> page = hasMore ? fetched.subList(0, safeLimit) : fetched;
        List<AdlQueuePositionResponse> positions = page.stream().map(this::response).toList();
        String next = hasMore ? encodeCursor(page.getLast()) : null;
        return new AdlQueueQueryResponse(
                positions.size(), positions, next, hasMore, "priorityScorePpm.desc", safeLimit);
    }

    public AdlEventQueryResponse events(
            Long userId, String asset, String instrumentId, AdlEventPageQuery query) {
        AdminCursorPage.CursorPage<AdlEventResponse> page =
                events.page(accountType(), userId, asset, instrumentId, query);
        return new AdlEventQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    private AdlQueuePositionResponse response(CoreAdlCandidateView value) {
        return new AdlQueuePositionResponse(
                value.userId(),
                value.asset(),
                value.instrumentId(),
                positionSide(value.positionSide()),
                value.signedQuantitySteps() > 0 ? AdlSide.LONG : AdlSide.SHORT,
                value.signedQuantitySteps(),
                value.entryPriceTicks(),
                value.markPriceTicks(),
                value.notionalUnits(),
                value.unrealizedProfitUnits(),
                value.marginUnits(),
                value.profitRatePpm(),
                value.effectiveLeveragePpm(),
                value.priorityScorePpm());
    }

    private static boolean isAfter(CoreAdlCandidateView value, CoreAdlCandidateView cursor) {
        return value.priorityScorePpm() < cursor.priorityScorePpm()
                || value.priorityScorePpm() == cursor.priorityScorePpm()
                        && (value.unrealizedProfitUnits() < cursor.unrealizedProfitUnits()
                                || value.unrealizedProfitUnits() == cursor.unrealizedProfitUnits()
                                        && (value.userId() > cursor.userId()
                                                || value.userId() == cursor.userId()
                                                        && value.instrumentId()
                                                                        .compareTo(
                                                                                cursor
                                                                                        .instrumentId())
                                                                > 0));
    }

    private static String encodeCursor(CoreAdlCandidateView value) {
        String raw =
                value.priorityScorePpm()
                        + ":"
                        + value.unrealizedProfitUnits()
                        + ":"
                        + value.userId()
                        + ":"
                        + value.instrumentId();
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static CoreAdlCandidateView decodeCursor(String cursor) {
        if (Guards.isBlank(cursor)) return null;
        try {
            String[] parts =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                            .split(":", 4);
            Guards.rejectIf(parts.length != 4, "invalid cursor");
            return new CoreAdlCandidateView(
                    Long.parseLong(parts[2]),
                    parts[3],
                    "USDT",
                    CoreMarginMode.CROSS,
                    CorePositionSide.NET,
                    1,
                    1,
                    1,
                    1,
                    1,
                    Long.parseLong(parts[1]),
                    1,
                    1,
                    1,
                    Long.parseLong(parts[0]));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("invalid cursor", exception);
        }
    }

    private static PositionSide positionSide(CorePositionSide side) {
        return switch (side) {
            case NET -> PositionSide.NET;
            case LONG -> PositionSide.LONG;
            case SHORT -> PositionSide.SHORT;
        };
    }

    private int normalizeLimit(int limit) {
        Guards.rejectIf(limit < 1 || limit > 1000, "limit must be in [1,1000]");
        return limit;
    }

    private String normalizeAsset(String asset) {
        if (asset == null || !asset.trim().toUpperCase().matches("[A-Z0-9]{2,20}")) {
            throw new IllegalArgumentException("invalid asset");
        }
        return asset.trim().toUpperCase();
    }

    private String accountType() {
        return properties.getAccountType();
    }

    public record AdlCycle(boolean enabled, int resolutions, int executed) {
        static AdlCycle disabled() {
            return new AdlCycle(false, 0, 0);
        }
    }
}
