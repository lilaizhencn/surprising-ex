package com.surprising.risk.provider.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.api.exception.ReadViewUnavailableException;
import com.surprising.risk.api.model.RiskApiModels.*;
import com.surprising.risk.provider.config.RiskProperties;
import com.surprising.trading.api.model.TradingApiModels.*;
import java.time.Instant;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

@Repository
public class CoreRiskLiquidationProjectionRepository {
    private final JpaSqlOperations jdbcTemplate;
    private final ProductLine productLine;

    public CoreRiskLiquidationProjectionRepository(
            JpaSqlOperations jdbcTemplate, RiskProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.productLine = properties.getProductLine();
    }

    public List<LiquidationCandidateResponse> find(
            LiquidationCandidateStatus status, int limit, Long afterId, boolean descending) {
        String statuses =
                switch (status) {
                    case NEW -> "('PLANNED')";
                    case PROCESSING -> "('ORDERED','INSURANCE_REQUIRED','ADL_REQUIRED')";
                    case COMPLETED -> "('COMPLETED')";
                    case CANCELED -> "('CANCELED')";
                };
        long cursor = afterId == null ? (descending ? Long.MAX_VALUE : 0L) : afterId;
        String sql =
                "SELECT liquidation_id, user_id, instrument_id, asset, margin_mode, position_side,"
                        + " signed_quantity_steps, status, updated_at_epoch_ms FROM"
                        + " trading_liquidations WHERE product_line = ? AND status IN "
                        + statuses
                        + " AND liquidation_id "
                        + (descending ? "<" : ">")
                        + " ? ORDER BY liquidation_id "
                        + (descending ? "DESC" : "ASC")
                        + " LIMIT ?";
        try {
            return jdbcTemplate.query(
                    sql,
                    (rs, rowNum) ->
                            new LiquidationCandidateResponse(
                                    rs.getLong("liquidation_id"),
                                    null,
                                    rs.getLong("user_id"),
                                    rs.getString("instrument_id"),
                                    MarginMode.valueOf(rs.getString("margin_mode")),
                                    PositionSide.valueOf(rs.getString("position_side")),
                                    productLine.accountTypeCode(),
                                    rs.getString("asset"),
                                    rs.getLong("signed_quantity_steps"),
                                    null,
                                    null,
                                    null,
                                    null,
                                    mapStatus(rs.getString("status")),
                                    Instant.ofEpochMilli(rs.getLong("updated_at_epoch_ms"))),
                    productLine,
                    cursor,
                    limit);
        } catch (DataAccessException failure) {
            throw new ReadViewUnavailableException("LIQUIDATION_READ_VIEW_UNAVAILABLE", failure);
        } catch (IllegalArgumentException invalid) {
            throw new ReadViewUnavailableException("LIQUIDATION_READ_VIEW_INVALID", invalid);
        }
    }

    private static LiquidationCandidateStatus mapStatus(String value) {
        return switch (value) {
            case "ORDERED", "INSURANCE_REQUIRED", "ADL_REQUIRED" ->
                    LiquidationCandidateStatus.PROCESSING;
            case "COMPLETED" -> LiquidationCandidateStatus.COMPLETED;
            case "PLANNED" -> LiquidationCandidateStatus.NEW;
            case "CANCELED" -> LiquidationCandidateStatus.CANCELED;
            default ->
                    throw new ReadViewUnavailableException("LIQUIDATION_READ_VIEW_INVALID_STATUS");
        };
    }
}
