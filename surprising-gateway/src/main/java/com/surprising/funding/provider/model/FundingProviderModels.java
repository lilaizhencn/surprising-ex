package com.surprising.funding.provider.model;

import com.surprising.funding.api.model.FundingApiModels.FundingRateResponse;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;

public final class FundingProviderModels {
    private FundingProviderModels() {}

    /** 首次冻结的结算身份与费率，驱动同一确定性分页命令链。 */
    public record CoreFundingSettlement(long settlementId, FundingRateResponse rate) {}

    /** Controller已绑定的原生分页条件；SQL列名仅由各Repository选择。 */
    public record FundingPageQuery(int limit, boolean descending, AdminCursorPage.Cursor cursor) {}

    public record FundingRateInput(
            String instrumentId,
            long sequence,
            long premiumRatePpm,
            long interestRatePpm,
            long fundingRateFloorPpm,
            long fundingRateCapPpm,
            int fundingIntervalHours,
            Instant eventTime) {}
}
