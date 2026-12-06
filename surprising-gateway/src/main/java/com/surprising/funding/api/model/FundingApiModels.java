package com.surprising.funding.api.model;

import com.surprising.trading.api.model.TradingApiModels.*;
import java.time.Instant;
import java.util.List;

public final class FundingApiModels {
    private FundingApiModels() {}

    public record FundingPaymentQueryResponse(
            int count,
            List<FundingPaymentResponse> payments,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record FundingPaymentResponse(
            long paymentId,
            long settlementId,
            long userId,
            String instrumentId,
            MarginMode marginMode,
            PositionSide positionSide,
            String asset,
            long signedQuantitySteps,
            long notionalUnits,
            long fundingRatePpm,
            long amountUnits,
            Instant createdAt) {
        public FundingPaymentResponse {
            marginMode = MarginMode.defaultIfNull(marginMode);
            positionSide = PositionSide.defaultIfNull(positionSide);
        }
    }

    /**
     * Final rate comes from committed Core history. Prediction components not retained in old Core
     * commands remain unknown, rather than being reconstructed from a current quote.
     */
    public record FundingRateHistoryResponse(
            String instrumentId,
            long sequence,
            long fundingRatePpm,
            Long premiumRatePpm,
            Long interestRatePpm,
            Instant fundingTime,
            Integer fundingIntervalHours,
            String status,
            Instant eventTime) {}

    public record FundingRateQueryResponse(
            int count,
            List<FundingRateHistoryResponse> rates,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    public record FundingRateResponse(
            String instrumentId,
            long sequence,
            long fundingRatePpm,
            long premiumRatePpm,
            long interestRatePpm,
            Instant fundingTime,
            int fundingIntervalHours,
            String status,
            Instant eventTime) {}

    public record FundingSettlementResponse(
            long settlementId,
            String instrumentId,
            Instant fundingTime,
            long fundingRatePpm,
            long totalLongPaymentUnits,
            long totalShortPaymentUnits,
            int positionCount,
            String status,
            Instant createdAt,
            Instant updatedAt) {}
}
