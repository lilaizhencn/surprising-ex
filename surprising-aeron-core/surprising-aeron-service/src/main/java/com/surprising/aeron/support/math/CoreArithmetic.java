package com.surprising.aeron.support.math;

import com.surprising.aeron.protocol.CoreGuards;
import java.math.BigInteger;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/** 金额和比例计算共用的整数工具。long 中间值溢出时尝试大整数，但最终返回 long 时仍会检查范围。构造约定：只提供整数计算，不能创建实例来保存任何业务资金状态。 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class CoreArithmetic {
    private static final BigInteger PPM = BigInteger.valueOf(1_000_000L);

    public static long scaledFloorCapped(
            long value, long multiplier, long divisor, long floor, long cap) {
        CoreGuards.rejectIf(
                value < 0 || multiplier < 0 || divisor <= 0 || floor < 0 || cap < 0,
                "invalid scaled limit input");
        try {
            long scaled = Math.multiplyExact(value, multiplier) / divisor;
            return Math.min(Math.max(scaled, floor), cap);
        } catch (ArithmeticException overflow) {
            return big(value)
                    .multiply(big(multiplier))
                    .divide(big(divisor))
                    .max(big(floor))
                    .min(big(cap))
                    .longValueExact();
        }
    }

    public static long scalePpmCeiling(long value, long ratePpm) {
        try {
            return divideCeiling(Math.multiplyExact(value, ratePpm), 1_000_000L);
        } catch (ArithmeticException overflow) {
            return divideCeiling(big(value).multiply(big(ratePpm)), PPM);
        }
    }

    public static long scalePpmFloor(long value, long divisorValue) {
        try {
            return Math.multiplyExact(value, 1_000_000L) / divisorValue;
        } catch (ArithmeticException overflow) {
            return big(value).multiply(PPM).divide(big(divisorValue)).longValueExact();
        }
    }

    public static long scalePpmSquaredCeiling(long value, long firstRatePpm, long secondRatePpm) {
        try {
            long numerator =
                    Math.multiplyExact(Math.multiplyExact(value, firstRatePpm), secondRatePpm);
            return divideCeiling(numerator, 1_000_000_000_000L);
        } catch (ArithmeticException overflow) {
            return divideCeiling(
                    big(value).multiply(big(firstRatePpm)).multiply(big(secondRatePpm)),
                    PPM.multiply(PPM));
        }
    }

    public static long divideCeiling(BigInteger numerator, BigInteger denominator) {
        BigInteger[] values = numerator.divideAndRemainder(denominator);
        return (values[1].signum() == 0 ? values[0] : values[0].add(BigInteger.ONE))
                .longValueExact();
    }

    public static long divideCeiling(long numerator, long denominator) {
        long quotient = numerator / denominator;
        return numerator % denominator == 0 ? quotient : Math.addExact(quotient, 1);
    }

    public static long divideRounded(BigInteger numerator, BigInteger denominator) {
        BigInteger[] values = numerator.divideAndRemainder(denominator);
        BigInteger result =
                values[1].shiftLeft(1).compareTo(denominator) >= 0
                        ? values[0].add(BigInteger.ONE)
                        : values[0];
        return result.longValueExact();
    }

    public static long divideRounded(long numerator, long denominator) {
        long quotient = numerator / denominator;
        long remainder = numerator % denominator;
        boolean roundsUp =
                remainder > denominator / 2
                        || (denominator % 2 == 0 && remainder == denominator / 2);
        return roundsUp ? Math.addExact(quotient, 1) : quotient;
    }

    public static BigInteger big(long value) {
        return BigInteger.valueOf(value);
    }
}
