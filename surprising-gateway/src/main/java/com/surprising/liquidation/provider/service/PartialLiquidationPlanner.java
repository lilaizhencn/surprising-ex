package com.surprising.liquidation.provider.service;

import com.surprising.instrument.api.math.PerpetualContractMath;
import com.surprising.instrument.api.model.InstrumentApiModels.ContractType;
import com.surprising.instrument.api.model.InstrumentApiModels.RiskLimitBracket;
import com.surprising.trading.api.utils.Guards;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 渐进式阶梯分级减仓规划器 (Partial Liquidation Planner)。 遵循持仓梯度（RiskLimitBrackets），计算最小安全减仓量，防止极端行情下一次性砸盘冲击深度。
 */
@Component
public class PartialLiquidationPlanner {
    public long calculateReductionSteps(
            long currentQuantitySteps,
            long markPriceTicks,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScale,
            List<RiskLimitBracket> brackets) {
        return calculateReductionSteps(
                ContractType.LINEAR_PERPETUAL,
                currentQuantitySteps,
                markPriceTicks,
                notionalMultiplierUnits,
                priceTickUnits,
                settleScale,
                brackets);
    }

    /**
     * 计算应执行的分级减仓数量，严格区分 U 本位线性合约与币本位反向合约的名义价值公式。
     */
    public long calculateReductionSteps(
            ContractType contractType,
            long currentQuantitySteps,
            long markPriceTicks,
            long notionalMultiplierUnits,
            long priceTickUnits,
            long settleScale,
            List<RiskLimitBracket> brackets) {
        if (contractType == null
                || contractType.isOption()
                || contractType == ContractType.SPOT
                || currentQuantitySteps <= 0
                || markPriceTicks <= 0
                || notionalMultiplierUnits <= 0
                || priceTickUnits <= 0
                || settleScale <= 0
                || Guards.isEmpty(brackets)) {
            return currentQuantitySteps;
        }
        long currentNotional =
                PerpetualContractMath.notionalUnits(
                        contractType,
                        currentQuantitySteps,
                        markPriceTicks,
                        notionalMultiplierUnits,
                        priceTickUnits,
                        settleScale);
        // 升序排列梯度
        List<RiskLimitBracket> sorted =
                brackets.stream()
                        .sorted(Comparator.comparingInt(RiskLimitBracket::bracketNo))
                        .toList();
        // 寻找当前处于哪一个梯度
        RiskLimitBracket currentBracket = null;
        RiskLimitBracket lowerBracket = null;
        for (int i = 0; i < sorted.size(); i++) {
            RiskLimitBracket b = sorted.get(i);
            if (currentNotional >= b.notionalFloorUnits()) {
                currentBracket = b;
                lowerBracket = i > 0 ? sorted.get(i - 1) : null;
            }
        }
        // 如果在最低档 (Tier 1) 或没有更低档，必须全额减仓
        if (lowerBracket == null || currentBracket == null || currentBracket.bracketNo() <= 1) {
            return currentQuantitySteps;
        }
        // 目标是将名义价值降到 lowerBracket 的上限 notionalCapUnits
        long targetCap = lowerBracket.notionalCapUnits();
        if (targetCap >= currentNotional) {
            return currentQuantitySteps;
        }
        // 计算目标持仓数量 targetSteps
        long unitNotional =
                PerpetualContractMath.notionalPerStepUnits(
                        contractType,
                        markPriceTicks,
                        notionalMultiplierUnits,
                        priceTickUnits,
                        settleScale);
        if (unitNotional <= 0) {
            return currentQuantitySteps;
        }
        long targetSteps = targetCap / unitNotional;
        if (targetSteps >= currentQuantitySteps) {
            return currentQuantitySteps;
        }
        long reduction = currentQuantitySteps - targetSteps;
        return Math.max(1L, reduction);
    }
}
