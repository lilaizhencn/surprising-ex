package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedFundingPage;
import com.surprising.jdbc.JdbcRows;
import com.surprising.realtime.provider.export.model.CommittedProjectionRows.FundingCursor;
import com.surprising.trading.api.utils.Guards;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问core_funding_page_projection；在原资金费结算身份锁内记录页并校验重放身份。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedFundingPageRepository {
    private final JdbcClient jdbc;

    public CommittedFundingPageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insertOrVerify(CommittedFundingPage page) {
        var c = page.command();
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param(page.product().name() + ':' + c.instrumentId() + ':' + c.settlementId())
                .query(rs -> {});
        Object[] args = {
            page.product().name(),
            page.clusterPosition(),
            c.instrumentId(),
            c.settlementId(),
            c.cursorUserId(),
            page.progress().nextCursorUserId(),
            c.fundingRatePpm(),
            page.progress().complete(),
            page.occurredAt()
        };
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO funding_settlement_pages(product_line,cluster_position,instrument_id,
                                  settlement_id,cursor_user_id,next_cursor_user_id,funding_rate_ppm,complete,occurred_at_epoch_ms)
                                VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING\
                                """)
                        .params(args)
                        .update();
        if (inserted == 0) {
            Integer matches =
                    jdbc.sql(
                                    """
                                    SELECT count(*) FROM funding_settlement_pages WHERE product_line=? AND cluster_position=?
                                      AND instrument_id=? AND settlement_id=? AND cursor_user_id=? AND next_cursor_user_id=?
                                      AND funding_rate_ppm=? AND complete=? AND occurred_at_epoch_ms=?\
                                    """)
                            .params(args)
                            .query(Integer.class)
                            .single();
            Guards.rejectStateIf(
                    matches == null || matches != 1, "conflicting committed funding page identity");
            return false;
        }
        return true;
    }

    public List<FundingCursor> cursors(CommittedFundingPage page) {
        var c = page.command();
        return jdbc.sql(
                        "SELECT cursor_user_id,next_cursor_user_id,funding_rate_ppm,complete FROM"
                            + " funding_settlement_pages WHERE product_line=? AND instrument_id=?"
                            + " AND settlement_id=? ORDER BY cluster_position")
                .params(JdbcRows.enumName(page.product()), c.instrumentId(), c.settlementId())
                .query(JdbcRows.mapperFor(FundingCursor.class))
                .list();
    }
}
