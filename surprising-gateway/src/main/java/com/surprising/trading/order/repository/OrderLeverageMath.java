package com.surprising.trading.order.repository;

import com.surprising.trading.api.utils.Guards;
import java.math.BigInteger;

/** 不使用浮点运算转换杠杆 ppm 和保证金率 ppm。 */
public final class OrderLeverageMath {

    private static final BigInteger PPM = BigInteger.valueOf(1_000_000L);
    private static final BigInteger PPM_SQUARED = PPM.multiply(PPM);

    private OrderLeverageMath() {}

    public static long initialMarginRateFromLeveragePpm(long leveragePpm) {
        Guards.rejectIf(leveragePpm < 1_000_000L, "leveragePpm must be at least 1x");
        BigInteger[] qr = PPM_SQUARED.divideAndRemainder(BigInteger.valueOf(leveragePpm));
        return (qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE)).longValueExact();
    }

    public static long leveragePpmFromInitialMarginRate(long initialMarginRatePpm) {
        Guards.rejectIf(initialMarginRatePpm <= 0, "initialMarginRatePpm must be positive");
        return PPM_SQUARED.divide(BigInteger.valueOf(initialMarginRatePpm)).longValueExact();
    }
}
