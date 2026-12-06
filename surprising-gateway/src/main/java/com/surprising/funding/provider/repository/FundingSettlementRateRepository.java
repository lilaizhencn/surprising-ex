package com.surprising.funding.provider.repository;

import com.surprising.funding.api.model.FundingApiModels.FundingRateResponse;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.jpa.JpaSqlOperations;
import java.util.Objects;
import org.springframework.stereotype.Repository;

/** 仅访问funding_settlement_rates，冻结首次选中的结算费率，后续预测不得替换。 */
@Repository
public class FundingSettlementRateRepository {
    private final JpaSqlOperations jdbcTemplate;
    private final FundingProperties properties;

    public FundingSettlementRateRepository(
            JpaSqlOperations jdbcTemplate, FundingProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    public FundingRateResponse reserve(FundingRateResponse rate, long settlementId) {
        jdbcTemplate.update(
                """
                INSERT INTO funding_settlement_rates(product_line,instrument_id,settlement_id,sequence,
                  funding_time,funding_interval_hours,funding_rate_ppm,premium_rate_ppm,interest_rate_ppm,event_time)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING\
                """,
                properties.getProductLine(),
                rate.instrumentId(),
                settlementId,
                rate.sequence(),
                rate.fundingTime(),
                rate.fundingIntervalHours(),
                rate.fundingRatePpm(),
                rate.premiumRatePpm(),
                rate.interestRatePpm(),
                rate.eventTime());
        return Objects.requireNonNull(
                jdbcTemplate.queryForObject(
                        "SELECT *, 'PREDICTED' AS status FROM funding_settlement_rates WHERE"
                                + " product_line=? AND instrument_id=? AND settlement_id=?",
                        FundingRateResponse.class,
                        properties.getProductLine(),
                        rate.instrumentId(),
                        settlementId));
    }
}
