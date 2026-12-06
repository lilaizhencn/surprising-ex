package com.surprising.asset.service;

import com.surprising.asset.model.AssetConfiguration.*;
import com.surprising.asset.repository.*;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/** 按币种锁串行修改基础配置和网络配置；配置与审计同事务提交。 */
@Service
public class AssetConfigurationService {
    private static final Set<String> VALID_ASSET_TYPES =
            Set.of("STABLECOIN", "CRYPTO", "MEME", "DEFI", "RWA", "FIAT_EQUIVALENT");
    private final AssetRepository assets;
    private final AssetNetworkRepository networks;
    private final AssetConfigurationChangeRepository changes;
    private final ObjectMapper json;

    public AssetConfigurationService(
            AssetRepository assets,
            AssetNetworkRepository networks,
            AssetConfigurationChangeRepository changes,
            ObjectMapper json) {
        this.assets = assets;
        this.networks = networks;
        this.changes = changes;
        this.json = json;
    }

    public List<Asset> list(boolean listedOnly) {
        return assets.list(listedOnly);
    }

    public Optional<Network> findRoute(String assetCode, String chain) {
        return assets.byAccountingCode(assetCode)
                .flatMap(asset ->
                        networks.list(asset.assetId()).stream()
                                .filter(network -> network.networkCode().equals(chain))
                                .findFirst());
    }

    public List<Network> networks(int assetId) {
        requireAsset(assetId);
        return networks.list(assetId);
    }

    @Transactional
    public Asset save(AssetRequest request, long operatorId) {
        requireOperator(operatorId);
        requireScale(request.scaleUnits());
        Guards.rejectIf(
                !VALID_ASSET_TYPES.contains(request.assetType()),
                () -> "unsupported assetType: " + request.assetType());
        Guards.rejectIf(
                request.displayDecimals() == null
                        || request.displayDecimals() < 0
                        || request.displayDecimals() > 18,
                "displayDecimals must be between 0 and 18");
        Guards.rejectIf(
                request.collateralHaircutPpm() == null
                        || request.collateralHaircutPpm() < 0
                        || request.collateralHaircutPpm() > 1_000_000L,
                "collateralHaircutPpm must be between 0 and 1000000");
        if (!request.listed()
                && (request.tradingEnabled()
                        || request.depositEnabled()
                        || request.withdrawalEnabled()
                        || request.transferEnabled()
                        || Boolean.TRUE.equals(request.internalTransferEnabled())
                        || Boolean.TRUE.equals(request.c2cEnabled())
                        || Boolean.TRUE.equals(request.collateralEnabled()))) {
            throw new IllegalArgumentException(
                    "unlisted asset cannot enable trading, deposit, withdrawal, transfer, c2c or"
                            + " collateral");
        }
        Asset before = null;
        if (request.assetId() != null) {
            before =
                    assets.lock(request.assetId())
                            .orElseThrow(() -> new IllegalArgumentException("asset not found"));
            requireRevision(request.revision(), before.revision());
            Guards.rejectIf(
                    !before.asset().equals(request.asset())
                            || before.scaleUnits() != request.scaleUnits(),
                    "accounting code and scale cannot change for an existing asset");
            if (!request.listed()
                    && networks.list(before.assetId()).stream()
                            .anyMatch(n -> n.depositEnabled() || n.withdrawalEnabled())) {
                throw new IllegalStateException(
                        "disable deposit and withdrawal networks before unlisting the asset");
            }
            if (!request.depositEnabled()) {
                networks.disableDepositByAsset(before.assetId());
            }
            if (!request.withdrawalEnabled()) {
                networks.disableWithdrawalByAsset(before.assetId());
            }
        } else if (request.revision() != 0) {
            throw new IllegalArgumentException("new asset revision must be zero");
        }
        Asset after = assets.save(request);
        changes.append(
                after.assetId(), null, operatorId, request.reason(), encode(before), encode(after));
        return after;
    }

    @Transactional
    public Network saveNetwork(int assetId, NetworkRequest request, long operatorId) {
        requireOperator(operatorId);
        Asset asset =
                assets.lock(assetId)
                        .orElseThrow(() -> new IllegalArgumentException("asset not found"));
        Guards.rejectStateIf(
                !asset.listed() && (request.depositEnabled() || request.withdrawalEnabled()),
                "unlisted asset cannot enable deposit or withdrawal");
        Guards.rejectStateIf(
                !asset.depositEnabled() && request.depositEnabled(),
                "asset deposit master switch is disabled");
        Guards.rejectStateIf(
                !asset.withdrawalEnabled() && request.withdrawalEnabled(),
                "asset withdrawal master switch is disabled");
        Guards.rejectIf(
                request.withdrawPrecision() == null
                        || request.withdrawPrecision() < 0
                        || request.withdrawPrecision() > request.chainDecimals(),
                "withdrawPrecision must be between 0 and chainDecimals");
        Guards.rejectIf(
                request.unlockConfirmations() == null
                        || request.unlockConfirmations() < request.confirmations(),
                "unlockConfirmations must be >= confirmations");
        Guards.rejectIf(
                request.estimatedArrivalMinutes() == null || request.estimatedArrivalMinutes() < 0,
                "estimatedArrivalMinutes must be non-negative");
        requireRegex(request.addressRegex(), "addressRegex");
        requireRegex(request.memoRegex(), "memoRegex");
        requireAmount(request.minDeposit(), asset.scaleUnits(), request.chainDecimals(), false);
        requireAmount(request.minWithdrawal(), asset.scaleUnits(), request.chainDecimals(), false);
        requireAmount(request.withdrawalFee(), asset.scaleUnits(), request.chainDecimals(), true);
        if (request.maxWithdrawal() != null) {
            requireAmount(
                    request.maxWithdrawal(), asset.scaleUnits(), request.chainDecimals(), false);
            Guards.rejectIf(
                    request.maxWithdrawal().compareTo(request.minWithdrawal()) < 0,
                    "maxWithdrawal must be >= minWithdrawal");
        }
        if (request.dailyMaxWithdrawal() != null) {
            requireAmount(
                    request.dailyMaxWithdrawal(),
                    asset.scaleUnits(),
                    request.chainDecimals(),
                    false);
            Guards.rejectIf(
                    request.dailyMaxWithdrawal().compareTo(request.minWithdrawal()) < 0,
                    "dailyMaxWithdrawal must be >= minWithdrawal");
            Guards.rejectIf(
                    request.maxWithdrawal() != null
                            && request.dailyMaxWithdrawal().compareTo(request.maxWithdrawal()) < 0,
                    "dailyMaxWithdrawal must be >= maxWithdrawal");
        }
        if (request.autoAuditMaxAmount() != null) {
            requireAmount(
                    request.autoAuditMaxAmount(),
                    asset.scaleUnits(),
                    request.chainDecimals(),
                    true);
        }
        Guards.rejectIf(
                request.withdrawalFee().compareTo(request.minWithdrawal()) >= 0,
                "withdrawal fee must be below minimum withdrawal");
        Network before = null;
        if (request.networkId() != null) {
            before =
                    networks.lock(assetId, request.networkId())
                            .orElseThrow(() ->
                                    new IllegalArgumentException("network not found for asset"));
            requireRevision(request.revision(), before.revision());
            if (!before.networkCode().equals(request.networkCode())
                    || !Objects.equals(before.contractAddress(), request.contractAddress())
                    || before.nativeAsset() != request.nativeAsset()
                    || before.chainDecimals() != request.chainDecimals()) {
                throw new IllegalArgumentException(
                        "network identity, contract and chain units cannot change");
            }
        } else if (request.revision() != 0) {
            throw new IllegalArgumentException("new network revision must be zero");
        }
        Network after = networks.save(assetId, request);
        changes.append(
                assetId,
                after.networkId(),
                operatorId,
                request.reason(),
                encode(before),
                encode(after));
        return after;
    }

    /**
     * Platform fee is deducted from the requested gross amount. Chain Gas is accounted by custody
     * separately.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public WithdrawalQuote lockWithdrawalQuote(String assetCode, String chain, String amount) {
        Asset asset =
                assets.byAccountingCode(assetCode)
                        .orElseThrow(() ->
                                new IllegalArgumentException("asset is not listed for withdrawal"));
        assets.lock(asset.assetId())
                .orElseThrow(
                        () -> new IllegalArgumentException("asset is not listed for withdrawal"));
        return withdrawalQuote(assetCode, chain, amount);
    }

    public WithdrawalQuote withdrawalQuote(String assetCode, String chain, String amount) {
        Asset asset =
                assets.byAccountingCode(assetCode)
                        .filter(a -> a.listed() && a.withdrawalEnabled())
                        .orElseThrow(() ->
                                new IllegalArgumentException("asset is not listed for withdrawal"));
        Network route =
                networks.list(asset.assetId()).stream()
                        .filter(network ->
                                network.networkCode().equals(chain)
                                        && network.enabled()
                                        && network.withdrawalEnabled())
                        .findFirst()
                        .orElseThrow(() ->
                                new IllegalArgumentException(
                                        "withdrawal network is disabled for this asset"));
        Guards.rejectIf(
                route.maintenanceMode(), "withdrawal network is currently under maintenance");
        long grossUnits = amountUnits(assetCode, amount);
        BigDecimal gross = new BigDecimal(amount);
        Guards.rejectIf(
                gross.compareTo(route.minWithdrawal()) < 0,
                "amount is below the minimum withdrawal");
        Guards.rejectIf(
                route.maxWithdrawal() != null && gross.compareTo(route.maxWithdrawal()) > 0,
                "amount exceeds maximum single withdrawal");
        Guards.rejectIf(
                gross.stripTrailingZeros().scale() > route.withdrawPrecision(),
                () ->
                        "amount exceeds network withdrawal precision ("
                                + route.withdrawPrecision()
                                + " decimals)");
        requireAmount(gross, asset.scaleUnits(), route.chainDecimals(), false);
        requireAmount(route.withdrawalFee(), asset.scaleUnits(), route.chainDecimals(), true);
        long feeUnits =
                route.withdrawalFee()
                        .multiply(BigDecimal.valueOf(asset.scaleUnits()))
                        .longValueExact();
        long receivedUnits = Math.subtractExact(grossUnits, feeUnits);
        Guards.rejectIf(receivedUnits <= 0, "withdrawal amount must exceed the platform fee");
        return new WithdrawalQuote(
                asset.asset(),
                chain,
                gross.stripTrailingZeros().toPlainString(),
                grossUnits,
                route.withdrawalFee().stripTrailingZeros().toPlainString(),
                feeUnits,
                gross.subtract(route.withdrawalFee()).stripTrailingZeros().toPlainString(),
                receivedUnits,
                route.networkId(),
                route.revision());
    }

    public record WithdrawalQuote(
            String asset,
            String chain,
            String amount,
            @com.fasterxml.jackson.annotation.JsonFormat(
                            shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
                    long amountUnits,
            String fee,
            @com.fasterxml.jackson.annotation.JsonFormat(
                            shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
                    long feeUnits,
            String receivedAmount,
            @com.fasterxml.jackson.annotation.JsonFormat(
                            shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
                    long receivedUnits,
            int networkId,
            long networkRevision) {}

    public long amountUnits(String accountingCode, String amount) {
        Asset asset =
                assets.byAccountingCode(accountingCode)
                        .orElseThrow(() -> new IllegalArgumentException("asset not found"));
        try {
            BigDecimal value = new BigDecimal(amount);
            Guards.rejectIf(value.signum() <= 0, "amount must be positive");
            return value.multiply(BigDecimal.valueOf(asset.scaleUnits())).longValueExact();
        } catch (ArithmeticException | NumberFormatException | NullPointerException ex) {
            throw new IllegalArgumentException("amount is not an exact accounting unit amount", ex);
        }
    }

    private Asset requireAsset(int assetId) {
        return assets.find(assetId)
                .orElseThrow(() -> new IllegalArgumentException("asset not found"));
    }

    private static void requireScale(long scale) {
        Guards.rejectIf(scale <= 0, "invalid accounting scale");
        while (scale > 1 && scale % 10 == 0) scale /= 10;
        Guards.rejectIf(scale != 1, "accounting scale must be a power of ten");
    }

    private static void requireAmount(
            BigDecimal value, long scale, int decimals, boolean zeroAllowed) {
        Guards.rejectIf(
                value == null || value.signum() < 0 || (!zeroAllowed && value.signum() == 0),
                "invalid network amount");
        try {
            value.multiply(BigDecimal.valueOf(scale)).longValueExact();
            value.setScale(decimals, java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException(
                    "network amount exceeds accounting range or asset/network precision", ex);
        }
    }

    private static void requireRevision(long expected, long current) {
        if (expected != current)
            throw new IllegalStateException("configuration changed; reload before saving");
    }

    private static void requireOperator(long operatorId) {
        Guards.rejectIf(operatorId <= 0, "authenticated administrator is required");
    }

    private static void requireRegex(String regex, String field) {
        if (Guards.isEmpty(regex)) return;
        Guards.rejectIf(regex.length() > 300, () -> field + " is too long");
        try {
            Pattern.compile(regex);
        } catch (PatternSyntaxException ex) {
            throw new IllegalArgumentException("invalid " + field + ": " + ex.getDescription(), ex);
        }
    }

    private String encode(Object value) {
        return value == null ? null : json.writeValueAsString(value);
    }
}
