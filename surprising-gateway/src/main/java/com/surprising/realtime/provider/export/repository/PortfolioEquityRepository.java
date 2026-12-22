package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedPortfolioSnapshot;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 仅访问portfolio_equities；同一截止时刻的所有用户权益由Service事务统一发布。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class PortfolioEquityRepository {
    private final JdbcTemplate batches;
    private final ObjectMapper json = new ObjectMapper();

    public PortfolioEquityRepository(JdbcTemplate batches) {
        this.batches = batches;
    }

    public void persist(CommittedPortfolioSnapshot s) {
        batches.batchUpdate(
                "INSERT INTO portfolio_equities VALUES (?,?,?,?,?::jsonb)",
                s.users().entrySet(),
                256,
                (ps, e) -> {
                    ps.setString(1, s.productLine().name());
                    ps.setLong(2, s.asOfEpochMillis());
                    ps.setLong(3, e.getKey());
                    ps.setBoolean(4, e.getValue().complete());
                    ps.setString(5, json.writeValueAsString(e.getValue().netAssetUnits()));
                });
    }
}
