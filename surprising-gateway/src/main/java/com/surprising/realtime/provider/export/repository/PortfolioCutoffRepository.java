package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedPortfolioSnapshot;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问core_portfolio_cutoff；截止元数据与权益写入由Service事务聚合，删除保留原外键级联。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioCutoffRepository {
    private final JdbcClient jdbc;

    public PortfolioCutoffRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean contains(ProductLine product, long cutoff) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM portfolio_cutoffs WHERE product_line=?"
                                        + " AND cutoff_epoch_ms=?)")
                        .params(JdbcRows.enumName(product), cutoff)
                        .query(Boolean.class)
                        .single());
    }

    public int insert(
            CommittedPortfolioSnapshot s,
            long position,
            long stateSequence,
            long flowCoveredFrom,
            boolean opening) {
        return jdbc.sql(
                        "INSERT INTO portfolio_cutoffs VALUES (?,?,?,?,?,?,?) ON CONFLICT"
                                + " (product_line,cutoff_epoch_ms) DO NOTHING")
                .params(
                        JdbcRows.enumName(s.productLine()),
                        s.asOfEpochMillis(),
                        position,
                        stateSequence,
                        s.sourceTimestamp(),
                        flowCoveredFrom,
                        opening)
                .update();
    }

    public void markOpening(ProductLine product, long cutoff) {
        jdbc.sql(
                        "UPDATE portfolio_cutoffs SET day_opening=true WHERE product_line=? AND"
                                + " cutoff_epoch_ms=?")
                .params(JdbcRows.enumName(product), cutoff)
                .update();
    }

    public void prune(ProductLine product, long opening, long minute) {
        jdbc.sql(
                        "DELETE FROM portfolio_cutoffs WHERE product_line=? AND ((NOT day_opening"
                                + " AND cutoff_epoch_ms<?) OR cutoff_epoch_ms<?)")
                .params(JdbcRows.enumName(product), minute - 120_000, opening - 86_400_000)
                .update();
    }
}
