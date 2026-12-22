package com.surprising.funding.provider.repository;

import com.surprising.funding.api.model.FundingApiModels.FundingRateResponse;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.jdbc.JdbcRows;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问funding_settlement_rates，冻结首次选中的结算费率，后续预测不得替换。 */
@Repository
@RequiredArgsConstructor
public class FundingSettlementRateRepository {
    private final JdbcClient jdbc;
    private final FundingProperties properties;

    public FundingRateResponse reserve(FundingRateResponse rate, long settlementId) {
        jdbc.sql(
                        """
                        INSERT INTO funding_settlement_rates(product_line,instrument_id,settlement_id,sequence,
                          funding_time,funding_interval_hours,funding_rate_ppm,premium_rate_ppm,interest_rate_ppm,event_time)
                        VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING\
                        """)
                .params(
                        JdbcRows.enumName(properties.getProductLine()),
                        rate.instrumentId(),
                        settlementId,
                        rate.sequence(),
                        JdbcRows.timestamp(rate.fundingTime()),
                        rate.fundingIntervalHours(),
                        rate.fundingRatePpm(),
                        rate.premiumRatePpm(),
                        rate.interestRatePpm(),
                        JdbcRows.timestamp(rate.eventTime()))
                .update();
        return Objects.requireNonNull(
                jdbc.sql(
                                "SELECT *, 'PREDICTED' AS status FROM funding_settlement_rates"
                                        + " WHERE product_line=? AND instrument_id=? AND"
                                        + " settlement_id=?")
                        .params(
                                JdbcRows.enumName(properties.getProductLine()),
                                rate.instrumentId(),
                                settlementId)
                        .query(JdbcRows.mapperFor(FundingRateResponse.class))
                        .single());
    }
}
