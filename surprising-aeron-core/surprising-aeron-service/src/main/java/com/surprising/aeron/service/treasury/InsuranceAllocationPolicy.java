package com.surprising.aeron.service.treasury;

import com.surprising.aeron.model.CoreLiquidationState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.risk.RiskScanner;
import java.math.BigInteger;
import java.util.*;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;

/**
 * 按结算资产共享保险预算的确定性比例分配。先按触发价格序号、用户、合约、持仓方向及强平编号排序，以大整数计算各缺口比例，整除后的余数按该固定顺序逐项补一。候选唯一性及跨线程引用生命周期由调用方保证。构造约定：只提供保险索赔分组和分配静态入口，不允许单独实例化。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class InsuranceAllocationPolicy {
    private static final Comparator<RiskScanner.LiquidationOrder> CLAIM_ORDER =
            Comparator.comparingLong(RiskScanner.LiquidationOrder::triggerPriceSequence)
                    .thenComparingLong(RiskScanner.LiquidationOrder::userId)
                    .thenComparing(value -> value.instrument().instrumentId())
                    .thenComparingInt(value -> value.positionSide().ordinal())
                    .thenComparingLong(RiskScanner.LiquidationOrder::liquidationId);

    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class AllocationInputs {
        private final Map<Integer, ArrayList<RiskScanner.LiquidationOrder>> byAsset;
    }

    public static AllocationInputs prepareLaneAllocations(
            AccountBook accountBook, long[] ids, int[] assetIds, CoreInstrument[] instruments) {
        CoreGuards.rejectStateIf(
                accountBook.currentLaneCommandScope() == null,
                "insurance claim read requires Lane ownership");
        Map<Integer, ArrayList<RiskScanner.LiquidationOrder>> byAsset = new HashMap<>();
        for (int index = 0; index < ids.length; index++) {
            RiskScanner.LiquidationOrder value = accountBook.liquidation(ids[index]);
            CoreInstrument instrument = instruments[index];
            if (value == null
                    || value.status() != CoreLiquidationState.Status.INSURANCE_REQUIRED
                    || instrument == null
                    || instrument != value.instrument()) continue;
            byAsset.computeIfAbsent(assetIds[index], ignored -> new ArrayList<>()).add(value);
        }
        return new AllocationInputs(byAsset);
    }

    public static Map<Long, Long> allocations(SystemFunds ledger, AllocationInputs[] laneClaims) {
        Map<Integer, ArrayList<RiskScanner.LiquidationOrder>> merged = new HashMap<>();
        for (AllocationInputs inputs : laneClaims)
            if (inputs != null)
                // 当前资产需要分配的独占索赔列表，排序会改变列表顺序。
                inputs.byAsset.forEach((assetId, claims) ->
                        merged.computeIfAbsent(assetId, ignored -> new ArrayList<>())
                                .addAll(claims));
        Map<Long, Long> result = new HashMap<>();
        merged.forEach(
                (assetId, claims) -> allocateAsset(ledger.insurance(assetId), claims, result));
        return result;
    }

    public static long resolve(
            RiskScanner.LiquidationOrder[] receipts,
            int count,
            long liquidationId,
            int assetId,
            SystemFunds ledger) {
        ArrayList<RiskScanner.LiquidationOrder> claims = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            RiskScanner.LiquidationOrder value = receipts[index];
            if (value != null) claims.add(value);
        }
        if (claims.isEmpty()) return -1;
        claims.sort(CLAIM_ORDER);
        int targetIndex = -1;
        BigInteger total = BigInteger.ZERO;
        for (int index = 0; index < claims.size(); index++) {
            RiskScanner.LiquidationOrder claim = claims.get(index);
            total = total.add(BigInteger.valueOf(claim.deficitUnits()));
            if (claim.liquidationId() == liquidationId) targetIndex = index;
        }
        if (targetIndex != 0 || total.signum() == 0) return -1;
        BigInteger available =
                BigInteger.valueOf(Math.max(0, ledger.insurance(assetId))).min(total);
        if (available.signum() == 0) return 0;
        if (available.equals(total)) return claims.get(0).deficitUnits();
        BigInteger allocated = BigInteger.ZERO;
        long targetBase = 0;
        for (RiskScanner.LiquidationOrder claim : claims) {
            BigInteger share =
                    available.multiply(BigInteger.valueOf(claim.deficitUnits())).divide(total);
            allocated = allocated.add(share);
            if (claim.liquidationId() == liquidationId) targetBase = share.longValueExact();
        }
        int remainder = available.subtract(allocated).intValueExact();
        return targetBase + (remainder > 0 ? 1 : 0);
    }

    private static void allocateAsset(
            long availableUnits,
            ArrayList<RiskScanner.LiquidationOrder> claims,
            Map<Long, Long> result) {
        claims.sort(CLAIM_ORDER);
        BigInteger total = BigInteger.ZERO;
        for (RiskScanner.LiquidationOrder claim : claims)
            total = total.add(BigInteger.valueOf(claim.deficitUnits()));
        BigInteger available = BigInteger.valueOf(Math.max(0, availableUnits)).min(total);
        if (available.signum() == 0) {
            for (RiskScanner.LiquidationOrder claim : claims) result.put(claim.liquidationId(), 0L);
            return;
        }
        long[] base = new long[claims.size()];
        BigInteger allocated = BigInteger.ZERO;
        for (int index = 0; index < claims.size(); index++) {
            BigInteger share =
                    available
                            .multiply(BigInteger.valueOf(claims.get(index).deficitUnits()))
                            .divide(total);
            base[index] = share.longValueExact();
            allocated = allocated.add(share);
        }
        int remainder = available.subtract(allocated).intValueExact();
        for (int index = 0; index < claims.size(); index++) {
            long coverage = base[index] + (index < remainder ? 1 : 0);
            result.put(claims.get(index).liquidationId(), coverage);
        }
    }
}
