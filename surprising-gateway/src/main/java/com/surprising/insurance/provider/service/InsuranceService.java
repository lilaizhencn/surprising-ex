package com.surprising.insurance.provider.service;

import com.surprising.aeron.client.AeronLifecycleRetry;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.insurance.api.model.*;
import com.surprising.insurance.api.model.InsuranceModels.*;
import com.surprising.insurance.provider.config.InsuranceProperties;
import com.surprising.insurance.provider.model.InsuranceHistoryPageQuery;
import com.surprising.insurance.provider.repository.*;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class InsuranceService {
    private static final String DEFAULT_ACCOUNT_TYPE = "USDT_PERPETUAL";
    private final InsuranceProperties properties;
    private final InsuranceFundLedgerRepository ledgerRepository;
    private final InsuranceCoverageRepository coverageRepository;
    private final InsuranceAeronGateway aeron;
    private final AeronLifecycleRetry lifecycleRetry = AeronLifecycleRetry.shared();

    public InsuranceService(
            InsuranceProperties properties,
            InsuranceFundLedgerRepository ledgerRepository,
            InsuranceCoverageRepository coverageRepository,
            InsuranceAeronGateway aeron) {
        this.properties = properties;
        this.ledgerRepository = ledgerRepository;
        this.coverageRepository = coverageRepository;
        this.aeron = aeron;
    }

    private final java.util.concurrent.atomic.AtomicBoolean covering =
            new java.util.concurrent.atomic.AtomicBoolean();

    public CoverageCycle coverDeficits() {
        if (!covering.compareAndSet(false, true)) return CoverageCycle.disabled();
        try {
            return lifecycleRetry.execute(this::coverDeficitsInternal);
        } finally {
            covering.set(false);
        }
    }

    private CoverageCycle coverDeficitsInternal() {
        if (!properties.getCoverage().isEnabled()) {
            return CoverageCycle.disabled();
        }
        int batchSize = properties.getCoverage().getBatchSize();
        CoreLiquidationWorkView work =
                aeron.resolutionWork(
                        CoreLiquidationWorkView.Purpose.INSURANCE, 0, batchSize, 1_048_576);
        requireOwnedWork(work);
        int covered = 0;
        for (CoreLiquidationWorkView.Resolution resolution : work.resolutions()) {
            if (coverDeficit(
                    new com.surprising.insurance.provider.model.CoreLiquidationProjection(
                            resolution.liquidationId(),
                            resolution.userId(),
                            resolution.asset(),
                            resolution.deficitUnits()))) {
                covered++;
            }
        }
        return new CoverageCycle(
                true, work.resolutions().size(), covered, work.resolutions().size() - covered);
    }

    private void requireOwnedWork(CoreLiquidationWorkView work) {
        Guards.rejectStateIf(
                work.productLine() != properties.getProductLine(),
                "Core insurance work ProductLine mismatch");
        if (!work.actions().isEmpty()
                || work.resolutions().stream()
                        .anyMatch(value ->
                                value.purpose() != CoreLiquidationWorkView.Purpose.INSURANCE)) {
            throw new IllegalStateException("Core insurance authority mismatch");
        }
    }

    public InsuranceFundBalanceResponse adjustFund(InsuranceFundAdjustmentRequest request) {
        Guards.rejectIf(request.amountUnits() == 0, "amountUnits must not be zero");
        String asset = normalizeAsset(request.asset());
        String referenceId = normalizeReferenceId(request.referenceId());
        Instant now = Instant.now();
        long currentBalance = aeron.balance(asset);
        long nextBalance = Math.addExact(currentBalance, request.amountUnits());
        Guards.rejectIf(nextBalance < 0, "insufficient insurance fund balance");
        UUID commandId =
                stableId("INSURANCE_FUND:" + properties.getProductLine() + ':' + referenceId);
        aeron.command(
                CoreMessageType.ADJUST_INSURANCE_FUND,
                commandId,
                TradingCommandCodec.encodeAdjustInsuranceFund(
                        new AdjustInsuranceFundCommand(asset, request.amountUnits())));
        long committedBalance = aeron.balance(asset);
        return new InsuranceFundBalanceResponse(asset, committedBalance, now);
    }

    public InsuranceFundBalanceQueryResponse balances(String asset) {
        String normalized = Guards.isBlank(asset) ? null : normalizeAsset(asset);
        var rows =
                CoreStateQueryCodec.decodeTreasuryState(aeron.systemFunds()).stream()
                        .filter(value -> normalized == null || value.asset().equals(normalized))
                        .map(value ->
                                new InsuranceFundBalanceResponse(
                                        value.asset(),
                                        value.insuranceBalanceUnits(),
                                        Instant.now()))
                        .toList();
        return new InsuranceFundBalanceQueryResponse(rows.size(), rows);
    }

    public InsuranceLedgerQueryResponse ledger(String asset, InsuranceHistoryPageQuery query) {
        var page = ledgerRepository.page(accountType(), asset, query);
        return new InsuranceLedgerQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    public InsuranceCoverageQueryResponse coverages(
            Long userId, String asset, InsuranceHistoryPageQuery query) {
        var page = coverageRepository.page(accountType(), userId, asset, query);
        return new InsuranceCoverageQueryResponse(
                page.items().size(),
                page.items(),
                page.nextCursor(),
                page.hasMore(),
                page.sort(),
                page.limit());
    }

    private boolean coverDeficit(
            com.surprising.insurance.provider.model.CoreLiquidationProjection deficit) {
        long availableFund = aeron.balance(deficit.asset());
        long coverUnits = InsuranceMath.coverAmount(deficit.deficitUnits(), availableFund);
        if (coverUnits <= 0) {
            return false;
        }
        UUID commandId =
                stableId(
                        "INSURANCE_COVER:"
                                + properties.getProductLine()
                                + ':'
                                + deficit.liquidationId()
                                + ':'
                                + deficit.deficitUnits());
        aeron.command(
                CoreMessageType.RESOLVE_LIQUIDATION,
                commandId,
                TradingCommandCodec.encodeResolveLiquidation(
                        new ResolveLiquidationCommand(
                                deficit.liquidationId(),
                                ResolveLiquidationCommand.Resolution.INSURANCE,
                                coverUnits)));
        return true;
    }

    private static UUID stableId(String value) {
        return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
    }

    private String accountType() {
        return normalizeAccountType(properties.getAccountType());
    }

    private void requireProviderAccountType(String eventAccountType) {
        String providerAccountType = accountType();
        Guards.rejectIf(
                !Objects.equals(eventAccountType, providerAccountType),
                () ->
                        "liquidation fee account type "
                                + eventAccountType
                                + " does not match insurance provider account type "
                                + providerAccountType);
    }

    private String normalizeAccountType(String accountType) {
        return Guards.isBlank(accountType)
                ? DEFAULT_ACCOUNT_TYPE
                : accountType.trim().toUpperCase();
    }

    private String normalizeAsset(String asset) {
        Guards.requireNonBlank(asset, "asset is required");
        String normalized = asset.trim().toUpperCase();
        if (!normalized.matches("[A-Z0-9]{2,20}")) {
            throw new IllegalArgumentException("invalid asset: " + asset);
        }
        return normalized;
    }

    private String normalizeReferenceId(String referenceId) {
        Guards.requireNonBlank(referenceId, "referenceId is required");
        String normalized = referenceId.trim();
        Guards.rejectIf(normalized.length() > 128, "referenceId length must be <= 128");
        return normalized;
    }

    public record CoverageCycle(boolean enabled, int resolutions, int covered, int unresolved) {
        static CoverageCycle disabled() {
            return new CoverageCycle(false, 0, 0, 0);
        }
    }
}
