package com.surprising.aeron.service.liquidation;

import com.surprising.aeron.model.CoreLiquidationState;
import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.aeron.service.account.AccountPartition;
import com.surprising.aeron.service.risk.RiskScanner;
import org.eclipse.collections.impl.map.mutable.primitive.*;

/** 强平状态在 AccountPartition 中的活动索引维护操作。 */
public final class LiquidationIndexOps {
    private LiquidationIndexOps() {}

    public static boolean active(RiskScanner.LiquidationOrder liquidation) {
        return liquidation.status() != CoreLiquidationState.Status.COMPLETED
                && liquidation.status() != CoreLiquidationState.Status.CANCELED;
    }

    public static void indexActiveLiquidation(
            AccountPartition lane, RiskScanner.LiquidationOrder liquidation) {
        if (!active(liquidation)) return;
        IntObjectHashMap<LongObjectHashMap<Long>> bySymbol =
                lane.activeLiquidations(liquidation.userId());
        if (bySymbol == null) {
            bySymbol = new IntObjectHashMap<>();
            lane.storeActiveLiquidations(liquidation.userId(), bySymbol);
        }
        LongObjectHashMap<Long> bySide = bySymbol.get(liquidation.symbolId());
        if (bySide == null) {
            bySide = new LongObjectHashMap<>();
            bySymbol.put(liquidation.symbolId(), bySide);
        }
        Long current = bySide.get(liquidation.positionSide().ordinal());
        CoreGuards.rejectStateIf(
                current != null && current != liquidation.liquidationId(),
                "multiple active runtime liquidations for one position");
        bySide.put(liquidation.positionSide().ordinal(), liquidation.liquidationId());
    }

    public static void removeActiveLiquidation(
            AccountPartition lane, RiskScanner.LiquidationOrder liquidation) {
        if (!active(liquidation)) return;
        IntObjectHashMap<LongObjectHashMap<Long>> bySymbol =
                lane.activeLiquidations(liquidation.userId());
        LongObjectHashMap<Long> bySide =
                bySymbol == null ? null : bySymbol.get(liquidation.symbolId());
        if (bySide == null) return;
        bySide.remove(liquidation.positionSide().ordinal());
        if (bySide.isEmpty()) bySymbol.remove(liquidation.symbolId());
        if (bySymbol.isEmpty()) lane.removeActiveLiquidations(liquidation.userId());
    }
}
