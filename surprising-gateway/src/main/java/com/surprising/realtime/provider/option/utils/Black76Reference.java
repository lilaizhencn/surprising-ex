package com.surprising.realtime.provider.option.utils;

/** Black-76 只读参考模型：远期价格、零贴现、ACT/365F；不参与资金或风险准入。 */
public final class Black76Reference {
    private static final double SQRT_2 = Math.sqrt(2.0);
    private static final double INV_SQRT_PI = 1.0 / Math.sqrt(Math.PI);

    // W. J. Cody (1969) rational Chebyshev approximations for erf/erfc (full IEEE-754 double
    // precision).
    private static final double[] ERF_A = {
        3.16112374387056560e00,
        1.13864154151050156e02,
        3.77485237685302021e02,
        3.20937758913846947e03,
        1.85777706184603153e-1
    };
    private static final double[] ERF_B = {
        2.36012909523441209e01,
        2.44024637934444173e02,
        1.28261652607737228e03,
        2.84423683343917062e03
    };
    private static final double[] ERFC_C = {
        5.64188496988670089e-1,
        8.88314979438837594e00,
        6.61191906371416295e01,
        2.98635138197400131e02,
        8.81952221241769090e02,
        1.71204761263407058e03,
        2.05107837782607147e03,
        1.23033935479799725e03,
        2.15311535474403846e-8
    };
    private static final double[] ERFC_D = {
        1.57449261107098347e01,
        1.17693950891312499e02,
        5.37181101862009858e02,
        1.62138957456669019e03,
        3.29079923573345963e03,
        4.36261909014324716e03,
        3.43936767414372164e03,
        1.23033935480374942e03
    };
    private static final double[] TAIL_P = {
        3.05326634961232344e-1,
        3.60344899949804439e-1,
        1.25781726111229246e-1,
        1.60837851487422766e-2,
        6.58749161529837803e-4,
        1.63153871373020978e-2
    };
    private static final double[] TAIL_Q = {
        2.56852019228982242e00,
        1.87295284992346047e00,
        5.27905102951428412e-1,
        6.05183413124413191e-2,
        2.33520497626869185e-3
    };

    private Black76Reference() {}

    public record Greeks(
            double impliedVolatility,
            double forwardDelta,
            double forwardGamma,
            double vegaPerVolPoint,
            double thetaPerDay) {}

    public static Greeks infer(
            boolean call, double forward, double strike, double premium, double years) {
        if (!positive(forward) || !positive(strike) || !positive(premium) || !positive(years))
            return null;
        double intrinsic = Math.max(call ? forward - strike : strike - forward, 0);
        double upper = call ? forward : strike;
        // 零时间价值无法唯一反推波动率；越界报价不能靠钳制价格伪造 Greeks。
        if (premium <= intrinsic || premium >= upper) return null;
        double timeValue = premium - intrinsic;
        double headroom = upper - premium;
        // 距价格边界只有数个浮点单位时，IV 已不可辨识，不能返回任意迭代点。
        if (Math.min(timeValue, headroom) <= Math.ulp(upper) * 16) return null;
        double low = 0, high = 1;
        while (price(call, forward, strike, high) < premium && high < 32) high *= 2;
        double tolerance = Math.max(Math.ulp(premium) * 8, Math.min(timeValue, headroom) * 1e-10);
        double width = high;
        boolean converged = false;
        for (int i = 0; i < 160; i++) {
            width = (low + high) / 2;
            double value = price(call, forward, strike, width);
            if (Math.abs(value - premium) <= tolerance) {
                converged = true;
                break;
            }
            if (value < premium) low = width;
            else high = width;
        }
        if (!converged || width <= 0) return null;
        double rootTime = Math.sqrt(years);
        double volatility = width / rootTime;
        double d1 = (Math.log(forward) - Math.log(strike)) / width + width / 2;
        double density = Math.exp(-d1 * d1 / 2) / Math.sqrt(2 * Math.PI);
        double delta = call ? cdf(d1) : -cdf(-d1);
        double gamma = density / (forward * width);
        double vega = forward * density * rootTime / 100;
        double theta = -forward * density * volatility / (2 * rootTime * 365);
        if (!Double.isFinite(volatility)
                || !Double.isFinite(delta)
                || !Double.isFinite(gamma)
                || !Double.isFinite(vega)
                || !Double.isFinite(theta)) return null;
        return new Greeks(volatility, delta, gamma, vega, theta);
    }

    private static double price(boolean call, double forward, double strike, double width) {
        if (width == 0) return Math.max(call ? forward - strike : strike - forward, 0);
        double d1 = (Math.log(forward) - Math.log(strike)) / width + width / 2;
        double d2 = d1 - width;
        // 先算价外一侧，再用平价关系恢复价内侧，避免大额价内价格相减丢失时间价值。
        if (forward >= strike) {
            double put = strike * cdf(-d2) - forward * cdf(-d1);
            return call ? forward - strike + put : put;
        }
        double value = forward * cdf(d1) - strike * cdf(d2);
        return call ? value : strike - forward + value;
    }

    private static double cdf(double value) {
        return 0.5 * erfc(-value / SQRT_2);
    }

    private static double erfc(double x) {
        if (Double.isNaN(x)) return Double.NaN;
        double y = Math.abs(x);
        if (y <= 0.46875) {
            double y2 = y * y;
            double num = ERF_A[4] * y2;
            double den = y2;
            for (int i = 0; i < 3; i++) {
                num = (num + ERF_A[i]) * y2;
                den = (den + ERF_B[i]) * y2;
            }
            double erf = x * (num + ERF_A[3]) / (den + ERF_B[3]);
            return 1.0 - erf;
        }
        double result;
        if (y <= 4.0) {
            double num = ERFC_C[8] * y;
            double den = y;
            for (int i = 0; i < 7; i++) {
                num = (num + ERFC_C[i]) * y;
                den = (den + ERFC_D[i]) * y;
            }
            result = (num + ERFC_C[7]) / (den + ERFC_D[7]);
            double ysq = Math.floor(y * 16.0) / 16.0;
            double del = (y - ysq) * (y + ysq);
            result *= Math.exp(-ysq * ysq) * Math.exp(-del);
        } else if (y >= 26.543) {
            result = 0.0;
        } else {
            double invY2 = 1.0 / (y * y);
            double num = TAIL_P[5] * invY2;
            double den = invY2;
            for (int i = 0; i < 4; i++) {
                num = (num + TAIL_P[i]) * invY2;
                den = (den + TAIL_Q[i]) * invY2;
            }
            result = invY2 * (num + TAIL_P[4]) / (den + TAIL_Q[4]);
            result = (INV_SQRT_PI - result) / y;
            double ysq = Math.floor(y * 16.0) / 16.0;
            double del = (y - ysq) * (y + ysq);
            result *= Math.exp(-ysq * ysq) * Math.exp(-del);
        }
        return x < 0.0 ? 2.0 - result : result;
    }

    private static boolean positive(double value) {
        return Double.isFinite(value) && value > 0;
    }
}
