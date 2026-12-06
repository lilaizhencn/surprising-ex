package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.InstrumentApiModels.IndexSourceConfig;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只负责 {@code instrument_index_sources} 表。 */
@Repository
public class InstrumentIndexSourceRepository {
    private static final String INSERT_SQL =
            """
            INSERT INTO instrument_index_sources (
                instrument_id, product_line, source, enabled, base_url, path, source_symbol, parser,
                quote_currency, target_quote_currency, conversion_base_url, conversion_path,
                conversion_parser, conversion_mode, conversion_operation, fallback_weight_multiplier_ppm,
                websocket_enabled, websocket_url, websocket_subscribe_message, websocket_parser, weight_ppm
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)\
            """;
    private static final JpaSqlOperations.RowMapper<IndexSourceConfig> CONFIG_MAPPER =
            JpaSqlOperations.mapperFor(IndexSourceConfig.class);

    private final JpaSqlOperations jdbcTemplate;

    public InstrumentIndexSourceRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void delete(ProductLine line, int instrumentId) {
        jdbcTemplate.update(
                "DELETE FROM instrument_index_sources WHERE product_line=? AND instrument_id=?",
                line,
                instrumentId);
    }

    public void insertBatch(
            ProductLine productLine, int instrumentId, List<IndexSourceConfig> sources) {
        if (Guards.isEmpty(sources)) return;
        jdbcTemplate.batchUpdate(
                INSERT_SQL,
                sources.stream()
                        .map(s ->
                                new Object[] {
                                    instrumentId,
                                    productLine,
                                    s.source(),
                                    s.enabled(),
                                    s.baseUrl(),
                                    s.path(),
                                    s.sourceSymbol(),
                                    s.parser(),
                                    defaultText(s.quoteCurrency(), "USDT"),
                                    defaultText(s.targetQuoteCurrency(), "USDT"),
                                    s.conversionBaseUrl(),
                                    s.conversionPath(),
                                    s.conversionParser(),
                                    defaultText(s.conversionMode(), "DISCOUNT"),
                                    defaultText(s.conversionOperation(), "MULTIPLY"),
                                    s.fallbackWeightMultiplierPpm() > 0
                                            ? s.fallbackWeightMultiplierPpm()
                                            : 500_000L,
                                    s.websocketEnabled(),
                                    s.websocketUrl(),
                                    s.websocketSubscribeMessage(),
                                    s.websocketParser(),
                                    s.weightPpm()
                                })
                        .toList());
    }

    public Map<InstrumentKey, List<IndexSourceConfig>> findAll(List<InstrumentKey> keys) {
        if (Guards.isEmpty(keys)) return Map.of();
        List<Object> args = new ArrayList<>(keys.size() * 2);
        for (InstrumentKey key : keys) {
            args.add(key.instrumentId());
            args.add(key.productLine().name());
        }
        String tuples = String.join(", ", Collections.nCopies(keys.size(), "(?, ?)"));
        Map<InstrumentKey, List<IndexSourceConfig>> grouped = new LinkedHashMap<>();
        keys.forEach(key -> grouped.put(key, new ArrayList<>()));
        jdbcTemplate.query(
                "SELECT * FROM instrument_index_sources WHERE (instrument_id, product_line) IN ("
                        + tuples
                        + ") ORDER BY instrument_id, product_line, source",
                (rs, rowNum) -> {
                    var key =
                            new InstrumentKey(
                                    ProductLine.valueOf(rs.getString("product_line")),
                                    rs.getInt("instrument_id"));
                    grouped.computeIfAbsent(key, ignored -> new ArrayList<>())
                            .add(CONFIG_MAPPER.mapRow(rs, rowNum));
                    return null;
                },
                args.toArray());
        return grouped;
    }

    private static String defaultText(String value, String fallback) {
        return Guards.isBlank(value) ? fallback : value;
    }
}
