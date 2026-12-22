package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedFundingPage;
import com.surprising.jdbc.JdbcRows;
import com.surprising.realtime.provider.export.model.CommittedProjectionRows.FundingTotals;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问funding_settlements；Service确认游标链完整后发布结算汇总。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedFundingSettlementRepository {
    private final JdbcClient jdbc;

    public CommittedFundingSettlementRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void persist(CommittedFundingPage page, FundingTotals totals) {
        var c = page.command();
        jdbc.sql(
                        """
                        INSERT INTO funding_settlements(product_line,settlement_id,export_sequence,instrument_id,funding_rate_ppm,
                          command_status,result_code,total_long_payment_units,total_short_payment_units,position_count,occurred_at_epoch_ms)
                        VALUES (?,?,?,?,?,'APPLIED',?,?,?,?,?) ON CONFLICT (product_line,instrument_id,settlement_id) DO NOTHING\
                        """)
                .params(
                        JdbcRows.enumName(page.product()),
                        c.settlementId(),
                        page.clusterPosition(),
                        c.instrumentId(),
                        c.fundingRatePpm(),
                        page.resultCode(),
                        totals.longPayment(),
                        totals.shortPayment(),
                        totals.positions(),
                        page.occurredAt())
                .update();
    }
}
