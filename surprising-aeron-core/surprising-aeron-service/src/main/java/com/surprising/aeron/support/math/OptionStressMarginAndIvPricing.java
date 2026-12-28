package com.surprising.aeron.support.math;

import com.surprising.aeron.protocol.CoreGuards;
import com.surprising.instrument.api.model.InstrumentApiModels.OptionType;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * 欧式期权 20 情景（Spot × Vol × Time）压力网格保证金与自主盘口 IV / MarkPrice 定价引擎。
 * 与 {@code matchengine-raft} 对齐：5 档标的价格冲击（-20%/-10%/0/+10%/+20%）× 2 档波动率冲击（0/+10%）× 2 档时间衰减（0/1天），
 * 取 20 个情景中卖方最大亏损并叠加缓冲，且严格对 Short Put 按行权价封顶。
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class OptionStressMarginAndIvPricing {
    private static final double[] SPOT_SHOCKS = {-0.20, -0.10, 0.0, 0.10, 0.20};
    private static final double[] VOL_SHOCKS = {0.0, 0.10};
    private static final double[] TIME_SHOCKS_YEARS = {0.0, 1.0 / 365.0};
    private static final double MIN_IV = 0.01;
    private static final double MAX_IV = 5.00;
    private static final double SQRT_2PI = Math.sqrt(2.0 * Math.PI);

    public record BookOptionPricing(
            double bidIv,
            double askIv,
            double markIv,
            double markPrice,
            double delta,
            double gamma,
            double vega,
            double theta) {}

    public record StressMarginResult(
            double worstCaseLossPerUnit,
            double initialMarginPerUnit,
            double maintenanceMarginPerUnit) {}

    /** Black-76 / Black-Scholes（r=0 远期口径）欧式期权理论价。 */
    public static double blackScholesPrice(
            OptionType type, double forward, double strike, double timeYears, double vol) {
        CoreGuards.rejectIf(
                type == null || forward <= 0.0 || strike <= 0.0 || timeYears < 0.0 || vol < 0.0,
                "invalid Black-Scholes input");
        double intrinsic =
                type == OptionType.CALL
                        ? Math.max(0.0, forward - strike)
                        : Math.max(0.0, strike - forward);
        if (timeYears <= 1e-12 || vol <= 1e-12) {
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

    /** 由期权价格反推隐含波动率（Newton-Raphson + 二分保底，确保确定性收敛）。 */
    public static double impliedVolatility(
            OptionType type, double forward, double strike, double timeYears, double optionPrice) {
        CoreGuards.rejectIf(
                type == null
                        || forward <= 0.0
                        || strike <= 0.0
                        || timeYears <= 0.0
                        || optionPrice <= 0.0,
                "invalid implied volatility input");
        double intrinsic =
                type == OptionType.CALL
                        ? Math.max(0.0, forward - strike)
                        : Math.max(0.0, strike - forward);
        if (optionPrice <= intrinsic + 1e-12) {
            return MIN_IV;
        }
        double low = MIN_IV;
        double high = MAX_IV;
        double sigma = 0.60;
        double sqrtT = Math.sqrt(timeYears);
        for (int iter = 0; iter < 50; iter++) {
            double price = blackScholesPrice(type, forward, strike, timeYears, sigma);
            double diff = price - optionPrice;
            if (Math.abs(diff) <= 1e-9 * Math.max(1.0, optionPrice)) {
                return clamp(sigma, MIN_IV, MAX_IV);
            }
            if (diff > 0) {
                high = Math.min(high, sigma);
            } else {
                low = Math.max(low, sigma);
            }
            double d1 =
                    (Math.log(forward / strike) + 0.5 * sigma * sigma * timeYears)
                            / (sigma * sqrtT);
            double vega = forward * normPdf(d1) * sqrtT;
            double next =
                    vega > 1e-12 ? sigma - diff / vega : 0.5 * (low + high);
            if (next <= low || next >= high || Double.isNaN(next)) {
                next = 0.5 * (low + high);
            }
            sigma = next;
        }
        return clamp(0.5 * (low + high), MIN_IV, MAX_IV);
    }

    /** 基于本所盘口买卖一价反推 Bid/Ask IV、Mark IV、MarkPrice 与 Greeks。 */
    public static BookOptionPricing priceFromOrderBook(
            OptionType type,
            double forward,
            double strike,
            double timeYears,
            double bestBid,
            double bestAsk) {
        CoreGuards.rejectIf(
                bestBid <= 0.0 || bestAsk <= 0.0 || bestBid > bestAsk,
                "invalid order book bid/ask");
        double bidIv = impliedVolatility(type, forward, strike, timeYears, bestBid);
        double askIv = impliedVolatility(type, forward, strike, timeYears, bestAsk);
        double markIv = 0.5 * (bidIv + askIv);
        double markPrice = blackScholesPrice(type, forward, strike, timeYears, markIv);
        double sqrtT = Math.sqrt(timeYears);
        double d1 =
                (Math.log(forward / strike) + 0.5 * markIv * markIv * timeYears)
                        / (markIv * sqrtT);
        double pdf = normPdf(d1);
        double delta = type == OptionType.CALL ? normCdf(d1) : normCdf(d1) - 1.0;
        double gamma = pdf / (forward * markIv * sqrtT);
        double vega = forward * pdf * sqrtT;
        double theta = -(forward * pdf * markIv) / (2.0 * sqrtT);
        return new BookOptionPricing(bidIv, askIv, markIv, markPrice, delta, gamma, vega, theta);
    }

    /**
     * 20 情景压力网格计算卖方单份期权开仓/维持保证金：
     * - 5 档标的价格冲击 × 2 档波动率冲击 × 2 档时间冲击 = 20 情景；
     * - Short Put 保证金严格不超过行权价 {@code strike}；
     * - 叠加 {@code imBufferRatio} / {@code mmBufferRatio} 形成最终 IM / MM。
     */
    public static StressMarginResult computeShortStressMargin(
            OptionType type,
            double forward,
            double strike,
            double timeYears,
            double markIv,
            double markPrice,
            double imBufferRatio,
            double mmBufferRatio) {
        CoreGuards.rejectIf(
                type == null
                        || forward <= 0.0
                        || strike <= 0.0
                        || timeYears < 0.0
                        || markIv < 0.0
                        || markPrice < 0.0
                        || imBufferRatio < 1.0
                        || mmBufferRatio < 1.0,
                "invalid stress margin input");
        double worstScenarioPrice = markPrice;
        for (double spotShock : SPOT_SHOCKS) {
            double shockedForward = Math.max(1e-8, forward * (1.0 + spotShock));
            for (double volShock : VOL_SHOCKS) {
                double shockedVol = clamp(markIv + volShock, MIN_IV, MAX_IV);
                for (double timeDecay : TIME_SHOCKS_YEARS) {
                    double shockedTime = Math.max(0.0, timeYears - timeDecay);
                    double scenarioPrice =
                            blackScholesPrice(
                                    type, shockedForward, strike, shockedTime, shockedVol);
                    if (scenarioPrice > worstScenarioPrice) {
                        worstScenarioPrice = scenarioPrice;
                    }
                }
            }
        }
        double worstLoss = Math.max(0.0, worstScenarioPrice - markPrice);
        double rawMm = markPrice + worstLoss * mmBufferRatio;
        double rawIm = markPrice + worstLoss * imBufferRatio;
        if (type == OptionType.PUT) {
            rawMm = Math.min(rawMm, strike);
            rawIm = Math.min(rawIm, strike);
        }
        return new StressMarginResult(worstLoss, rawIm, rawMm);
    }

    /** 币本位（反向）欧式期权理论价（以标的币计价：USD 理论价 / forward）。 */
    public static double blackScholesInversePrice(
            OptionType type, double forward, double strike, double timeYears, double vol) {
        double usdPrice = blackScholesPrice(type, forward, strike, timeYears, vol);
        double coinPrice = usdPrice / forward;
        return type == OptionType.CALL ? Math.min(1.0, coinPrice) : coinPrice;
    }

    /** 由币本位权利金（标的币计价）反推隐含波动率。 */
    public static double inverseImpliedVolatility(
            OptionType type,
            double forward,
            double strike,
            double timeYears,
            double coinOptionPrice) {
        CoreGuards.rejectIf(
                forward <= 0.0 || coinOptionPrice <= 0.0,
                "invalid inverse implied volatility input");
        return impliedVolatility(type, forward, strike, timeYears, coinOptionPrice * forward);
    }

    /**
     * 基于币本位期权盘口买卖一价（标的币计价）反推 Bid/Ask IV、Mark IV、币本位 MarkPrice 与币本位 Greeks。
     * 行业标准币本位 Delta 需扣除权利金本身：{@code coinDelta = linearDelta - coinMarkPrice}。
     */
    public static BookOptionPricing priceInverseFromOrderBook(
            OptionType type,
            double forward,
            double strike,
            double timeYears,
            double bestBidCoin,
            double bestAskCoin) {
        CoreGuards.rejectIf(
                forward <= 0.0 || bestBidCoin <= 0.0 || bestAskCoin <= 0.0 || bestBidCoin > bestAskCoin,
                "invalid inverse order book bid/ask");
        BookOptionPricing linear =
                priceFromOrderBook(
                        type, forward, strike, timeYears, bestBidCoin * forward, bestAskCoin * forward);
        double markCoin = Math.min(type == OptionType.CALL ? 1.0 : Double.MAX_VALUE, linear.markPrice() / forward);
        double coinDelta = linear.delta() - markCoin;
        double coinVega = linear.vega() / forward;
        double coinTheta = linear.theta() / forward;
        return new BookOptionPricing(
                linear.bidIv(),
                linear.askIv(),
                linear.markIv(),
                markCoin,
                coinDelta,
                linear.gamma(),
                coinVega,
                coinTheta);
    }

    /**
     * 币本位（反向）卖方期权 20 情景压力网格保证金（结果以标的币为单位）：
     * - 每情景期权币价 = {@code blackScholesPrice(shockedForward) / shockedForward}；
     * - Short Inverse Call 保证金严格不超过 1.0 标的币；Short Inverse Put 在币本位下不设 1 币封顶。
     */
    public static StressMarginResult computeInverseShortStressMargin(
            OptionType type,
            double forward,
            double strike,
            double timeYears,
            double markIv,
            double markCoinPrice,
            double imBufferRatio,
            double mmBufferRatio) {
        CoreGuards.rejectIf(
                type == null
                        || forward <= 0.0
                        || strike <= 0.0
                        || timeYears < 0.0
                        || markIv < 0.0
                        || markCoinPrice < 0.0
                        || imBufferRatio < 1.0
                        || mmBufferRatio < 1.0,
                "invalid inverse stress margin input");
        double worstScenarioCoinPrice = markCoinPrice;
        for (double spotShock : SPOT_SHOCKS) {
            double shockedForward = Math.max(1e-8, forward * (1.0 + spotShock));
            for (double volShock : VOL_SHOCKS) {
                double shockedVol = clamp(markIv + volShock, MIN_IV, MAX_IV);
                for (double timeDecay : TIME_SHOCKS_YEARS) {
                    double shockedTime = Math.max(0.0, timeYears - timeDecay);
                    double scenarioCoinPrice =
                            blackScholesInversePrice(
                                    type, shockedForward, strike, shockedTime, shockedVol);
                    if (scenarioCoinPrice > worstScenarioCoinPrice) {
                        worstScenarioCoinPrice = scenarioCoinPrice;
                    }
                }
            }
        }
        double worstLossCoin = Math.max(0.0, worstScenarioCoinPrice - markCoinPrice);
        double rawMm = markCoinPrice + worstLossCoin * mmBufferRatio;
        double rawIm = markCoinPrice + worstLossCoin * imBufferRatio;
        if (type == OptionType.CALL) {
            rawMm = Math.min(rawMm, 1.0);
            rawIm = Math.min(rawIm, 1.0);
        }
        return new StressMarginResult(worstLossCoin, rawIm, rawMm);
    }

    private static double normPdf(double x) {
        return Math.exp(-0.5 * x * x) / SQRT_2PI;
    }

    /** Abramowitz & Stegun 7.1.26 标准正态分布 CDF 近似（误差 < 7.5e-8）。 */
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

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
