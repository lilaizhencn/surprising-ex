package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedFundingPage;
import com.surprising.jdbc.JdbcRows;
import com.surprising.realtime.provider.export.model.CommittedProjectionRows.FundingTotals;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问core_funding_payment_projection；按提交页写明细，并以NUMERIC精度汇总同一结算。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedFundingPaymentRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public CommittedFundingPaymentRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public void persist(CommittedFundingPage page) {
        if (page.payments().isEmpty()) return;
        batches.batchUpdate(
                """
                INSERT INTO funding_payments(product_line,export_sequence,payment_index,settlement_id,user_id,instrument_id,
                  margin_mode,position_side,asset,signed_quantity_steps,notional_units,funding_rate_ppm,amount_units,occurred_at_epoch_ms)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)\
                """,
                new BatchPreparedStatementSetter() {
                    public int getBatchSize() {
                        return page.payments().size();
                    }

                    public void setValues(java.sql.PreparedStatement s, int i)
                            throws java.sql.SQLException {
                        var p = page.payments().get(i);
                        s.setString(1, page.product().name());
                        s.setLong(2, page.clusterPosition());
                        s.setInt(3, i);
                        s.setLong(4, p.settlementId());
                        s.setLong(5, p.userId());
                        s.setString(6, p.instrumentId());
                        s.setString(7, p.marginMode().name());
                        s.setString(8, p.positionSide().name());
                        s.setString(9, p.asset());
                        s.setLong(10, p.signedQuantitySteps());
                        s.setLong(11, p.notionalUnits());
                        s.setLong(12, p.fundingRatePpm());
                        s.setLong(13, p.amountUnits());
                        s.setLong(14, page.occurredAt());
                    }
                });
    }

    public FundingTotals totals(CommittedFundingPage page) {
        return jdbc.sql(
                        """
                        SELECT COALESCE(sum(amount_units) FILTER (WHERE signed_quantity_steps>0),0),
                               COALESCE(sum(amount_units) FILTER (WHERE signed_quantity_steps<0),0), count(*)::integer
                          FROM funding_payments WHERE product_line=? AND instrument_id=? AND settlement_id=?\
                        """)
                .params(
                        JdbcRows.enumName(page.product()),
                        page.command().instrumentId(),
                        page.command().settlementId())
                .query(JdbcRows.mapperFor(FundingTotals.class))
                .single();
    }
}
