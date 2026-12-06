package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.InstrumentApiModels.RiskLimitBracket;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只负责 {@code instrument_risk_brackets} 表。 */
@Repository
public class InstrumentRiskBracketRepository {
    private static final String INSERT_SQL =
            """
            INSERT INTO instrument_risk_brackets (
                instrument_id, product_line, bracket_no, notional_floor_units, notional_cap_units,
                max_leverage_ppm, initial_margin_rate_ppm, maintenance_margin_rate_ppm, option_margin_factor_ppm
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)\
            """;
    private static final JpaSqlOperations.RowMapper<RiskLimitBracket> BRACKET_MAPPER =
            JpaSqlOperations.mapperFor(RiskLimitBracket.class);

    private final JpaSqlOperations jdbcTemplate;

    public InstrumentRiskBracketRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void delete(ProductLine line, int instrumentId) {
        jdbcTemplate.update(
                "DELETE FROM instrument_risk_brackets WHERE product_line=? AND instrument_id=?",
                line,
                instrumentId);
    }

    public void insertBatch(
            ProductLine productLine, int instrumentId, List<RiskLimitBracket> brackets) {
        if (Guards.isEmpty(brackets)) return;
        jdbcTemplate.batchUpdate(
                INSERT_SQL,
                brackets.stream()
                        .map(b ->
                                new Object[] {
                                    instrumentId,
                                    productLine,
                                    b.bracketNo(),
                                    b.notionalFloorUnits(),
                                    b.notionalCapUnits(),
                                    b.maxLeveragePpm(),
                                    b.initialMarginRatePpm(),
                                    b.maintenanceMarginRatePpm(),
                                    b.optionMarginFactorPpm()
                                })
                        .toList());
    }

    public Map<InstrumentKey, List<RiskLimitBracket>> findAll(List<InstrumentKey> keys) {
        if (Guards.isEmpty(keys)) return Map.of();
        List<Object> args = new ArrayList<>(keys.size() * 2);
        for (InstrumentKey key : keys) {
            args.add(key.instrumentId());
            args.add(key.productLine().name());
        }
        String tuples = String.join(", ", Collections.nCopies(keys.size(), "(?, ?)"));
        Map<InstrumentKey, List<RiskLimitBracket>> grouped = new LinkedHashMap<>();
        keys.forEach(key -> grouped.put(key, new ArrayList<>()));
        jdbcTemplate.query(
                """
                SELECT instrument_id, product_line, bracket_no, notional_floor_units, notional_cap_units,
                       max_leverage_ppm, initial_margin_rate_ppm, maintenance_margin_rate_ppm, option_margin_factor_ppm
                  FROM instrument_risk_brackets WHERE (instrument_id, product_line) IN (%s)
                 ORDER BY instrument_id, product_line, bracket_no\
                """
                        .formatted(tuples),
                (rs, rowNum) -> {
                    var key =
                            new InstrumentKey(
                                    ProductLine.valueOf(rs.getString("product_line")),
                                    rs.getInt("instrument_id"));
                    grouped.computeIfAbsent(key, ignored -> new ArrayList<>())
                            .add(BRACKET_MAPPER.mapRow(rs, rowNum));
                    return null;
                },
                args.toArray());
        return grouped;
    }
}
