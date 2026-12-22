package com.surprising.funding.provider.repository;

import com.surprising.funding.api.model.FundingApiModels.FundingRateHistoryResponse;
import com.surprising.funding.provider.config.FundingProperties;
import com.surprising.funding.provider.model.FundingProviderModels.FundingPageQuery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.util.ArrayList;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Final rate history is the product-isolated committed settlement projection. */
@Repository
@RequiredArgsConstructor
public class FundingRateRepository {
    private final JdbcClient jdbc;
    private final FundingProperties properties;

    /**
     * 必要关联只读：以core_funding_settlement_projection的APPLIED事实为准，同产品/合约/结算身份且费率一致时才关联funding_settlement_rates补充预测组成。
     */
    public AdminCursorPage.CursorPage<FundingRateHistoryResponse> historyPage(
            String instrumentId, FundingPageQuery query) {
        int safeLimit = query.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "eventTime", "event_time", "sequence", query.descending());
        var decoded = query.cursor();
        var args = new ArrayList<Object>();
        args.add(properties.getProductLine().name());
        args.add(instrumentId);
        AdminCursorPage.addCursorArgs(args, decoded);
        args.add(safeLimit + 1);
        var rows =
                jdbc.sql(
                                """
                                SELECT * FROM (
                                  SELECT p.instrument_id, p.export_sequence AS sequence, p.funding_rate_ppm,
                                         f.premium_rate_ppm, f.interest_rate_ppm, to_timestamp(p.settlement_id/1000.0) AS funding_time,
                                         f.funding_interval_hours, 'FINAL' AS status, to_timestamp(p.occurred_at_epoch_ms/1000.0) AS event_time
                                    FROM funding_settlements p
                                    LEFT JOIN funding_settlement_rates f ON f.product_line=p.product_line
                                      AND f.instrument_id=p.instrument_id AND f.settlement_id=p.settlement_id
                                      AND f.funding_rate_ppm=p.funding_rate_ppm
                                   WHERE p.product_line=? AND p.instrument_id=? AND p.command_status='APPLIED'
                                ) settled WHERE true %s ORDER BY %s %s, %s %s LIMIT ?\
                                """
                                        .formatted(
                                                AdminCursorPage.seekCondition(sortSpec, decoded),
                                                sortSpec.column(),
                                                sortSpec.directionSql(),
                                                sortSpec.idColumn(),
                                                sortSpec.directionSql()))
                        .params(JdbcRows.parameters(args.toArray()))
                        .query(JdbcRows.mapperFor(FundingRateHistoryResponse.class))
                        .list();
        return AdminCursorPage.page(
                rows,
                safeLimit,
                sortSpec,
                FundingRateHistoryResponse::eventTime,
                FundingRateHistoryResponse::sequence);
    }
}
