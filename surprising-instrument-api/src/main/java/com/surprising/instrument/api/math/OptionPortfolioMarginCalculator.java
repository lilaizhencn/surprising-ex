package com.surprising.instrument.api.math;

import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import java.util.List;

/**
 * 欧式期权与衍生品组合保证金（Portfolio Margin）20 情景压力网格计算器。
 * 同一标的下的期货/永续/期权多空头寸在 20 个（5 档标的价格冲击 × 2 档波动率冲击 × 2 档时间衰减）情景中
 * 逐情景净额冲抵盈亏，取组合最坏亏损叠加缓冲作为组合维持/开仓保证金，并输出相对逐仓/独立保证金的节省额。
 */
public final class OptionPortfolioMarginCalculator {
    private static final double[] SPOT_SHOCKS = {-0.20, -0.10, 0.0, 0.10, 0.20};
    private static final double[] VOL_SHOCKS = {0.0, 0.10};
    private static final double[] TIME_DECAY_YEARS = {0.0, 1.0 / 365.0};
    private static final double MIN_IV = 0.01;
    private static final double MAX_IV = 5.00;

    private OptionPortfolioMarginCalculator() {}

    /** 组合内单条仓位输入（可为期货/永续或欧式期权，支持 U 本位线性与币本位反向）。 */
    public record PortfolioLeg(
            String instrumentId,
            boolean isOption,
            OptionType optionType,
            double signedQuantity,
            double forwardPrice,
            double strikePrice,
            double timeYears,
            double impliedVol,
            double markPrice,
            long standaloneInitialMarginUnits,
            long standaloneMaintenanceMarginUnits,
            boolean isInverse) {
        public PortfolioLeg(
                String instrumentId,
                boolean isOption,
                OptionType optionType,
                double signedQuantity,
                double forwardPrice,
                double strikePrice,
                double timeYears,
                double impliedVol,
                double markPrice,
                long standaloneInitialMarginUnits,
                long standaloneMaintenanceMarginUnits) {
            this(
                    instrumentId,
                    isOption,
                    optionType,
                    signedQuantity,
                    forwardPrice,
                    strikePrice,
                    timeYears,
                    impliedVol,
                    markPrice,
                    standaloneInitialMarginUnits,
                    standaloneMaintenanceMarginUnits,
                    false);
        }
    }

    /** 组合保证金计算结果（最小整数结算单位）。 */
    public record PortfolioMarginSummary(
            int positionCount,
            long standaloneInitialMarginUnits,
            long standaloneMaintenanceMarginUnits,
            long portfolioInitialMarginUnits,
            long portfolioMaintenanceMarginUnits,
            long marginSavingsUnits,
            String worstScenarioLabel,
            long worstScenarioLossUnits) {}

    public static PortfolioMarginSummary evaluate(
            List<PortfolioLeg> legs, double imBufferRatio, double mmBufferRatio) {
        if (legs == null || legs.isEmpty()) {
            return new PortfolioMarginSummary(0, 0L, 0L, 0L, 0L, 0L, "NONE", 0L);
        }
        long standaloneIm = 0L;
        long standaloneMm = 0L;
        for (PortfolioLeg leg : legs) {
            standaloneIm = Math.addExact(standaloneIm, Math.max(0L, leg.standaloneInitialMarginUnits()));
            standaloneMm = Math.addExact(standaloneMm, Math.max(0L, leg.standaloneMaintenanceMarginUnits()));
        }

        double worstLoss = 0.0;
        String worstLabel = "BASE";
        for (double spotShock : SPOT_SHOCKS) {
            for (double volShock : VOL_SHOCKS) {
                for (double timeDecay : TIME_DECAY_YEARS) {
                    double scenarioPnl = 0.0;
                    for (PortfolioLeg leg : legs) {
                        if (leg.signedQuantity() == 0.0) continue;
                        double shockedForward = Math.max(1e-8, leg.forwardPrice() * (1.0 + spotShock));
                        double legPnl;
                        if (leg.isOption() && leg.optionType() != null) {
                            double shockedVol =
                                    Math.max(MIN_IV, Math.min(MAX_IV, leg.impliedVol() + volShock));
                            double shockedTime = Math.max(0.0, leg.timeYears() - timeDecay);
                            double scenarioOptPrice =
                                    blackScholesPrice(
                                            leg.optionType(),
                                            shockedForward,
                                            leg.strikePrice(),
                                            shockedTime,
                                            shockedVol);
                            if (leg.isInverse()) {
                                // 币本位期权情景价 = USD 理论价 / shockedForward；Call 封顶 1.0 币
                                double scenarioCoinPrice = scenarioOptPrice / shockedForward;
                                if (leg.optionType() == OptionType.CALL) {
                                    scenarioCoinPrice = Math.min(1.0, scenarioCoinPrice);
                                }
                                legPnl = leg.signedQuantity() * (scenarioCoinPrice - leg.markPrice());
                            } else {
                                if (leg.optionType() == OptionType.PUT) {
                                    scenarioOptPrice = Math.min(scenarioOptPrice, leg.strikePrice());
                                }
                                legPnl = leg.signedQuantity() * (scenarioOptPrice - leg.markPrice());
                            }
                        } else if (leg.isInverse()) {
                            // 币本位期货/永续对冲头寸：盈亏 = signedQuantity * (1/forward - 1/shockedForward)
                            legPnl =
                                    leg.signedQuantity()
                                            * ((1.0 / leg.forwardPrice()) - (1.0 / shockedForward));
                        } else {
                            // 线性期货/永续对冲头寸：盈亏 = signedQuantity * (shockedForward - forwardPrice)
                            legPnl = leg.signedQuantity() * (shockedForward - leg.forwardPrice());
                        }
                        scenarioPnl += legPnl;
                    }
                    double loss = Math.max(0.0, -scenarioPnl);
                    if (loss > worstLoss) {
                        worstLoss = loss;
                        worstLabel =
                                String.format(
                                        "SPOT%+.0f%%/VOL%+.0f%%/T-%dd",
                                        spotShock * 100.0,
                                        volShock * 100.0,
                                        Math.round(timeDecay * 365.0));
                    }
                }
            }
        }
        long worstLossUnits = Math.max(0L, Math.round(Math.ceil(worstLoss)));
        long rawPortfolioMm = Math.max(0L, Math.round(Math.ceil(worstLoss * mmBufferRatio)));
        long rawPortfolioIm = Math.max(0L, Math.round(Math.ceil(worstLoss * imBufferRatio)));
        // 组合保证金不超过独立保证金总和，确保组合冲抵永不劣于逐仓相加
        long portfolioMm = Math.min(standaloneMm, rawPortfolioMm);
        long portfolioIm = Math.min(standaloneIm, Math.max(portfolioMm, rawPortfolioIm));
        long savings = Math.max(0L, Math.subtractExact(standaloneIm, portfolioIm));
        return new PortfolioMarginSummary(
                legs.size(),
                standaloneIm,
                standaloneMm,
                portfolioIm,
                portfolioMm,
                savings,
                worstLabel,
                worstLossUnits);
    }

    private static double blackScholesPrice(
            OptionType type, double forward, double strike, double timeYears, double vol) {
        double intrinsic =
                type == OptionType.CALL
                        ? Math.max(0.0, forward - strike)
                        : Math.max(0.0, strike - forward);
        if (timeYears <= 1e-12 || vol <= 1e-12 || forward <= 0.0 || strike <= 0.0) {
            return intrinsic;
        }
        double sqrtT = Math.sqrt(timeYears);
        double sigmaSqrtT = vol * sqrtT;
        double d1 = (Math.log(forward / strike) + 0.5 * vol * vol * timeYears) / sigmaSqrtT;
        double d2 = d1 - sigmaSqrtT;
        if (type == OptionType.CALL) {
            return Math.max(intrinsic, forward * normCdf(d1) - strike * normCdf(d2));
        }
        return Math.max(intrinsic, strike * normCdf(-d2) - forward * normCdf(-d1));
    }

    private static double normCdf(double x) {
        double sign = x < 0.0 ? -1.0 : 1.0;
        double absX = Math.abs(x) / Math.sqrt(2.0);
        double t = 1.0 / (1.0 + 0.3275911 * absX);
        double y =
                1.0
                        - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t
                                        - 0.284496736)
                                        * t
                                + 0.254829592)
                                * t
                                * Math.exp(-absX * absX);
        return 0.5 * (1.0 + sign * y);
    }
}
