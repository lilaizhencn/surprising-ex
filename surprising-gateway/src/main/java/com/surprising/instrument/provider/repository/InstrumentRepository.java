package com.surprising.instrument.provider.repository;

import com.surprising.instrument.api.model.*;
import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.provider.model.InstrumentProviderModels.InstrumentPageQuery;
import com.surprising.instrument.provider.model.InstrumentProviderModels.InstrumentPageQuery.Cursor;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.product.api.utils.InstrumentIds;
import com.surprising.trading.api.utils.Guards;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 写入和锁仅访问instruments表；current/list/page以同SQL的assets标量子查询补充资产名称。 */
@Repository
public class InstrumentRepository {
    private static final String SELECT_INSTRUMENT_SQL =
            "SELECT i.*, (SELECT a.asset FROM assets a WHERE a.asset_id=i.base_asset_id) AS"
                + " base_asset, (SELECT a.asset FROM assets a WHERE a.asset_id=i.quote_asset_id) AS"
                + " quote_asset, (SELECT a.asset FROM assets a WHERE a.asset_id=i.settle_asset_id)"
                + " AS settle_asset, (SELECT a.asset FROM assets a WHERE"
                + " a.asset_id=i.contract_value_asset_id) AS contract_value_asset FROM instruments"
                + " i";
    private static final String INSERT_INSTRUMENT_SQL =
            """
            INSERT INTO instruments (instrument_id, symbol, change_id, last_change_id, instrument_type, contract_type, base_asset_id, quote_asset_id, settle_asset_id,
              contract_multiplier_ppm, contract_value_asset_id, price_tick_units, quantity_step_units, min_quantity_steps, max_quantity_steps, min_notional_units, max_notional_units, notional_multiplier_units,
              price_precision, quantity_precision, supported_order_types, supported_time_in_force, post_only_enabled, reduce_only_enabled, market_order_enabled,
              max_leverage_ppm, initial_margin_rate_ppm, maintenance_margin_rate_ppm, maker_fee_rate_ppm, taker_fee_rate_ppm, max_position_notional_units,
              user_open_interest_limit_rate_ppm, user_open_interest_limit_floor_units, funding_interval_hours, interest_rate_ppm, funding_rate_cap_ppm, funding_rate_floor_ppm,
              impact_notional_units, min_valid_index_sources, expiry_time, delivery_time, underlying_instrument_id, underlying_product_line, strike_price_units,
              option_type, option_exercise_style, settlement_method, status, effective_time, created_at, updated_at
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(product_line,instrument_id) DO UPDATE SET symbol=EXCLUDED.symbol, change_id=EXCLUDED.change_id, last_change_id=EXCLUDED.last_change_id, instrument_type=EXCLUDED.instrument_type, base_asset_id=EXCLUDED.base_asset_id, quote_asset_id=EXCLUDED.quote_asset_id, settle_asset_id=EXCLUDED.settle_asset_id, contract_multiplier_ppm=EXCLUDED.contract_multiplier_ppm, contract_value_asset_id=EXCLUDED.contract_value_asset_id, price_tick_units=EXCLUDED.price_tick_units, quantity_step_units=EXCLUDED.quantity_step_units, min_quantity_steps=EXCLUDED.min_quantity_steps, max_quantity_steps=EXCLUDED.max_quantity_steps, min_notional_units=EXCLUDED.min_notional_units, max_notional_units=EXCLUDED.max_notional_units, notional_multiplier_units=EXCLUDED.notional_multiplier_units, price_precision=EXCLUDED.price_precision, quantity_precision=EXCLUDED.quantity_precision, supported_order_types=EXCLUDED.supported_order_types, supported_time_in_force=EXCLUDED.supported_time_in_force, post_only_enabled=EXCLUDED.post_only_enabled, reduce_only_enabled=EXCLUDED.reduce_only_enabled, market_order_enabled=EXCLUDED.market_order_enabled, max_leverage_ppm=EXCLUDED.max_leverage_ppm, initial_margin_rate_ppm=EXCLUDED.initial_margin_rate_ppm, maintenance_margin_rate_ppm=EXCLUDED.maintenance_margin_rate_ppm, maker_fee_rate_ppm=EXCLUDED.maker_fee_rate_ppm, taker_fee_rate_ppm=EXCLUDED.taker_fee_rate_ppm, max_position_notional_units=EXCLUDED.max_position_notional_units, user_open_interest_limit_rate_ppm=EXCLUDED.user_open_interest_limit_rate_ppm, user_open_interest_limit_floor_units=EXCLUDED.user_open_interest_limit_floor_units, funding_interval_hours=EXCLUDED.funding_interval_hours, interest_rate_ppm=EXCLUDED.interest_rate_ppm, funding_rate_cap_ppm=EXCLUDED.funding_rate_cap_ppm, funding_rate_floor_ppm=EXCLUDED.funding_rate_floor_ppm, impact_notional_units=EXCLUDED.impact_notional_units, min_valid_index_sources=EXCLUDED.min_valid_index_sources, expiry_time=EXCLUDED.expiry_time, delivery_time=EXCLUDED.delivery_time, underlying_instrument_id=EXCLUDED.underlying_instrument_id, underlying_product_line=EXCLUDED.underlying_product_line, strike_price_units=EXCLUDED.strike_price_units, option_type=EXCLUDED.option_type, option_exercise_style=EXCLUDED.option_exercise_style, settlement_method=EXCLUDED.settlement_method, status=EXCLUDED.status, effective_time=EXCLUDED.effective_time, updated_at=EXCLUDED.updated_at\
            """;

    private static final int MAX_PAGE_LIMIT = 1000;
    private static final RowMapper<InstrumentResponse> ROW_MAPPER = (rs, n) -> toResponse(rs);
    private final JdbcClient jdbc;

    public InstrumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void saveCurrent(
            int instrumentId,
            String symbol,
            long changeId,
            long lastChangeId,
            InstrumentUpsertRequest r,
            Instant now) {
        Timestamp nowTs = Timestamp.from(now);
        jdbc.sql(INSERT_INSTRUMENT_SQL)
                .params(
                        instrumentId,
                        symbol,
                        changeId,
                        lastChangeId,
                        enumName(r.instrumentType()),
                        enumName(r.contractType()),
                        r.baseAssetId(),
                        r.quoteAssetId(),
                        r.settleAssetId(),
                        r.contractMultiplierPpm(),
                        r.contractValueAssetId(),
                        r.priceTickUnits(),
                        r.quantityStepUnits(),
                        r.minQuantitySteps(),
                        r.maxQuantitySteps(),
                        r.minNotionalUnits(),
                        r.maxNotionalUnits(),
                        r.notionalMultiplierUnits(),
                        r.pricePrecision(),
                        r.quantityPrecision(),
                        csv(r.supportedOrderTypes()),
                        csv(r.supportedTimeInForce()),
                        r.postOnlyEnabled(),
                        r.reduceOnlyEnabled(),
                        r.marketOrderEnabled(),
                        r.maxLeveragePpm(),
                        r.initialMarginRatePpm(),
                        r.maintenanceMarginRatePpm(),
                        r.makerFeeRatePpm(),
                        r.takerFeeRatePpm(),
                        r.maxPositionNotionalUnits(),
                        r.userOpenInterestLimitRatePpm(),
                        r.userOpenInterestLimitFloorUnits(),
                        r.fundingIntervalHours(),
                        r.interestRatePpm(),
                        r.fundingRateCapPpm(),
                        r.fundingRateFloorPpm(),
                        r.impactNotionalUnits(),
                        r.minValidIndexSources(),
                        ts(r.expiryTime()),
                        ts(r.deliveryTime()),
                        r.underlyingInstrumentId() == null
                                ? null
                                : InstrumentIds.parse(r.underlyingInstrumentId()),
                        enumName(r.underlyingProductLine()),
                        r.strikePriceUnits(),
                        enumName(r.optionType()),
                        enumName(r.optionExerciseStyle()),
                        enumName(r.settlementMethod()),
                        enumName(r.status()),
                        r.effectiveTime() == null ? nowTs : Timestamp.from(r.effectiveTime()),
                        nowTs,
                        nowTs)
                .update();
    }

    public Optional<Integer> firstTradingId(ProductLine line) {
        Guards.requireNonNull(line, "productLine is required");
        return jdbc.sql(
                        "SELECT instrument_id FROM instruments WHERE product_line=? AND"
                                + " status='TRADING' ORDER BY instrument_id LIMIT 1")
                .params(JdbcRows.enumName(line))
                .query(Integer.class)
                .optional();
    }

    public String snapshotVersion(ProductLine line) {
        return jdbc.sql(
                        "SELECT COALESCE((SELECT string_agg(instrument_id::text || ':' ||"
                            + " last_change_id::text, ',' ORDER BY instrument_id) FROM instruments"
                            + " WHERE product_line = ?), '') || '|' || COALESCE((SELECT"
                            + " string_agg(asset_id::text || ':' || revision::text, ',' ORDER BY"
                            + " asset_id) FROM assets), '')")
                .params(JdbcRows.enumName(line))
                .query(String.class)
                .single();
    }

    public int nextInstrumentId() {
        return jdbc.sql("SELECT nextval('instrument_identity_sequence')")
                .query(Integer.class)
                .single();
    }

    public Optional<InstrumentResponse> current(int instrumentId, ProductLine productLine) {
        Guards.rejectIf(
                instrumentId <= 0 || productLine == null,
                "productLine and positive instrumentId are required");
        return jdbc.sql(SELECT_INSTRUMENT_SQL + " WHERE product_line=? AND instrument_id=?")
                .params(JdbcRows.enumName(productLine), instrumentId)
                .query(ROW_MAPPER)
                .optional();
    }

    public void lockForUpdate(int instrumentId, ProductLine productLine) {
        Guards.rejectIf(
                productLine == null || instrumentId <= 0,
                "productLine and positive instrumentId are required");
        Guards.rejectIf(
                jdbc.sql(
                                "SELECT instrument_id FROM instruments WHERE product_line=? AND"
                                        + " instrument_id=? FOR UPDATE")
                        .params(JdbcRows.enumName(productLine), instrumentId)
                        .query(Integer.class)
                        .optional()
                        .isEmpty(),
                "instrument not found in product line");
    }

    public List<InstrumentResponse> list(
            ProductLine productLine, InstrumentType type, InstrumentStatus status) {
        var args = new ArrayList<Object>();
        var sql = new StringBuilder(SELECT_INSTRUMENT_SQL).append(" WHERE 1 = 1");
        appendFilters(sql, args, productLine, type, status);
        return jdbc.sql(sql.append(" ORDER BY i.symbol ASC").toString())
                .params(JdbcRows.parameters(args.toArray()))
                .query(ROW_MAPPER)
                .list();
    }

    public InstrumentPage listPage(
            ProductLine productLine,
            InstrumentType type,
            InstrumentStatus status,
            InstrumentPageQuery query) {
        int safeLimit = query.limit();
        InstrumentSort sortSpec = sqlSort(query.sort());
        Cursor cursor = query.cursor();
        var args = new ArrayList<Object>();
        var sql = new StringBuilder(SELECT_INSTRUMENT_SQL).append(" WHERE 1 = 1");
        appendFilters(sql, args, productLine, type, status);
        if (cursor != null) {
            String op = sortSpec.descending() ? "<" : ">";
            if (sortSpec.symbolSort()) {
                sql.append(" AND i.symbol ").append(op).append(" ?");
                args.add(cursor.symbol());
            } else {
                sql.append(" AND (")
                        .append(sortSpec.column())
                        .append(' ')
                        .append(op)
                        .append(" ? OR (")
                        .append(sortSpec.column())
                        .append(" = ? AND i.symbol ")
                        .append(op)
                        .append(" ?))");
                Timestamp cursorTs = Timestamp.from(cursor.timestamp());
                args.addAll(List.of(cursorTs, cursorTs, cursor.symbol()));
            }
        }
        sql.append(" ORDER BY ").append(sortSpec.orderBy()).append(" LIMIT ?");
        args.add(safeLimit + 1);
        List<InstrumentResponse> fetched =
                jdbc.sql(sql.toString())
                        .params(JdbcRows.parameters(args.toArray()))
                        .query(ROW_MAPPER)
                        .list();
        boolean hasMore = fetched.size() > safeLimit;
        List<InstrumentResponse> rows =
                List.copyOf(hasMore ? fetched.subList(0, safeLimit) : fetched);
        return new InstrumentPage(
                rows,
                hasMore && !rows.isEmpty()
                        ? encodeInstrumentCursor(rows.getLast(), sortSpec)
                        : null,
                hasMore,
                sortSpec.token(),
                safeLimit);
    }

    public List<InstrumentResponse> expiringContractsDue(
            ProductLine productLine, Instant now, int limit) {
        return contractsDue(
                productLine,
                "i.status IN ('PRE_TRADING', 'TRADING', 'HALT')",
                "i.expiry_time",
                now,
                limit);
    }

    public List<InstrumentResponse> settlingContractsDue(
            ProductLine productLine, Instant now, int limit) {
        return contractsDue(productLine, "i.status = 'SETTLING'", "i.delivery_time", now, limit);
    }

    private List<InstrumentResponse> contractsDue(
            ProductLine productLine, String statusClause, String timeCol, Instant now, int limit) {
        var args = new ArrayList<Object>(List.of(Timestamp.from(now)));
        var sql =
                new StringBuilder(SELECT_INSTRUMENT_SQL)
                        .append(" WHERE i.instrument_type IN ('DELIVERY', 'OPTION') AND ")
                        .append(statusClause)
                        .append(" AND ")
                        .append(timeCol)
                        .append(" IS NOT NULL AND ")
                        .append(timeCol)
                        .append(" <= ?");
        if (productLine != null) {
            sql.append(" AND i.contract_type=?");
            args.add(productLine.contractTypeCode());
        }
        sql.append(" ORDER BY ").append(timeCol).append(" ASC, i.symbol ASC LIMIT ?");
        args.add(Math.max(1, Math.min(limit, MAX_PAGE_LIMIT)));
        return jdbc.sql(sql.toString())
                .params(JdbcRows.parameters(args.toArray()))
                .query(ROW_MAPPER)
                .list();
    }

    private static void appendFilters(
            StringBuilder sql,
            List<Object> args,
            ProductLine productLine,
            InstrumentType type,
            InstrumentStatus status) {
        if (productLine != null) {
            sql.append(" AND i.contract_type=?");
            args.add(productLine.contractTypeCode());
        }
        if (type != null) {
            sql.append(" AND i.instrument_type = ?");
            args.add(type.name());
        }
        if (status != null) {
            sql.append(" AND i.status = ?");
            args.add(status.name());
        }
    }

    private static String enumName(Enum<?> value) {
        return Guards.enumName(value);
    }

    private static Timestamp ts(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static InstrumentResponse toResponse(ResultSet rs) throws SQLException {
        return new InstrumentResponse(
                rs.getInt("instrument_id"),
                rs.getInt("base_asset_id"),
                rs.getInt("quote_asset_id"),
                rs.getInt("settle_asset_id"),
                rs.getInt("contract_value_asset_id"),
                rs.getString("symbol"),
                rs.getLong("change_id"),
                InstrumentType.valueOf(rs.getString("instrument_type")),
                ContractType.valueOf(rs.getString("contract_type")),
                rs.getString("base_asset"),
                rs.getString("quote_asset"),
                rs.getString("settle_asset"),
                rs.getLong("contract_multiplier_ppm"),
                rs.getString("contract_value_asset"),
                rs.getLong("price_tick_units"),
                rs.getLong("quantity_step_units"),
                rs.getLong("min_quantity_steps"),
                rs.getLong("max_quantity_steps"),
                rs.getLong("min_notional_units"),
                rs.getLong("max_notional_units"),
                rs.getLong("notional_multiplier_units"),
                rs.getInt("price_precision"),
                rs.getInt("quantity_precision"),
                parseCsv(rs.getString("supported_order_types")),
                parseCsv(rs.getString("supported_time_in_force")),
                rs.getBoolean("post_only_enabled"),
                rs.getBoolean("reduce_only_enabled"),
                rs.getBoolean("market_order_enabled"),
                rs.getLong("max_leverage_ppm"),
                rs.getLong("initial_margin_rate_ppm"),
                rs.getLong("maintenance_margin_rate_ppm"),
                rs.getLong("maker_fee_rate_ppm"),
                rs.getLong("taker_fee_rate_ppm"),
                rs.getLong("max_position_notional_units"),
                rs.getLong("user_open_interest_limit_rate_ppm"),
                rs.getLong("user_open_interest_limit_floor_units"),
                rs.getInt("funding_interval_hours"),
                rs.getLong("interest_rate_ppm"),
                rs.getLong("funding_rate_cap_ppm"),
                rs.getLong("funding_rate_floor_ppm"),
                rs.getLong("impact_notional_units"),
                rs.getInt("min_valid_index_sources"),
                JdbcRows.toInstant(rs, "expiry_time"),
                JdbcRows.toInstant(rs, "delivery_time"),
                rs.getString("underlying_instrument_id"),
                JdbcRows.getEnum(rs, "underlying_product_line", ProductLine.class),
                JdbcRows.getNullableLong(rs, "strike_price_units"),
                JdbcRows.getEnum(rs, "option_type", OptionType.class),
                JdbcRows.getEnum(rs, "option_exercise_style", OptionExerciseStyle.class),
                JdbcRows.getEnum(rs, "settlement_method", ContractSettlementMethod.class),
                InstrumentStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("effective_time").toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                List.of(),
                List.of(),
                rs.getLong("last_change_id"));
    }

    private static InstrumentSort sqlSort(InstrumentPageQuery.Sort sort) {
        String column =
                switch (sort) {
                    case SYMBOL_ASC, SYMBOL_DESC -> "i.symbol";
                    case UPDATED_AT_ASC, UPDATED_AT_DESC -> "i.updated_at";
                    case CREATED_AT_ASC, CREATED_AT_DESC -> "i.created_at";
                };
        return new InstrumentSort(sort.token(), sort.field(), column, sort.descending());
    }

    private static String encodeInstrumentCursor(InstrumentResponse r, InstrumentSort sort) {
        String sortValue =
                switch (sort.field()) {
                    case "symbol" -> r.symbol();
                    case "updatedAt" -> r.updatedAt().toString();
                    case "createdAt" -> r.createdAt().toString();
                    default ->
                            throw new IllegalArgumentException("unsupported sort: " + sort.token());
                };
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString((sortValue + "|" + r.symbol()).getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> parseCsv(String csv) {
        return Guards.isBlank(csv)
                ? List.of()
                : Arrays.stream(csv.split(","))
                        .map(String::trim)
                        .filter(v -> !v.isBlank())
                        .toList();
    }

    private static String csv(List<String> values) {
        return Guards.isEmpty(values)
                ? ""
                : String.join(
                        ",", values.stream().map(String::trim).map(String::toUpperCase).toList());
    }

    public record InstrumentPage(
            List<InstrumentResponse> instruments,
            String nextCursor,
            boolean hasMore,
            String sort,
            int limit) {}

    private record InstrumentSort(String token, String field, String column, boolean descending) {
        String orderBy() {
            String dir = descending ? "DESC" : "ASC";
            return symbolSort() ? column + " " + dir : column + " " + dir + ", i.symbol " + dir;
        }

        boolean symbolSort() {
            return "symbol".equals(field);
        }
    }
}
