package com.surprising.trading.order.repository;

import static org.assertj.core.api.Assertions.*;

import com.surprising.product.api.ProductLine;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named = "INSTRUMENT_TEST_JDBC_URL", matches = ".+")
class TradeProjectionPostgresTest {
    @Test
    void privateFillsPreserveBothSelfTradeSidesAcrossOneRowPagesAndRedactCounterparties() {
        ready(ProductLine.SPOT);
        add(ProductLine.SPOT, 10, 0, 1000, 7, 8);
        add(ProductLine.SPOT, Long.MAX_VALUE, 1, 2000, 7, 7);
        var fills =
                new ArrayList<
                        com.surprising.trading.api.model.TradingApiModels.TradeFillResponse>();
        String cursor = null;
        do {
            var page = fills(ProductLine.SPOT, 7, null, null, null, null, 1, cursor);
            assertThat(page.userId()).isEqualTo(7);
            assertThat(page.count()).isEqualTo(1);
            fills.addAll(page.trades());
            cursor = page.nextCursor();
        } while (cursor != null);
        assertThat(fills)
                .extracting(v -> v.liquidityRole())
                .containsExactly("TAKER", "MAKER", "TAKER");
        assertThat(fills).extracting(v -> v.side().name()).containsExactly("BUY", "SELL", "BUY");
        assertThat(fills.get(1).orderId()).isEqualTo(9007199254740993L);
        assertThat(fills.get(1).feeRatePpm()).isEqualTo(-100);
        assertThat(fills.get(0).orderId()).isEqualTo(Long.MAX_VALUE);
        String json = new tools.jackson.databind.json.JsonMapper().writeValueAsString(fills);
        assertThat(json)
                .doesNotContain(
                        "takerUserId",
                        "makerUserId",
                        "takerOrderId",
                        "makerOrderId",
                        "clusterPosition",
                        "executionIndex");
    }

    @Test
    void privateFiltersApplyToTheUsersOwnOrderAndInclusiveEventTimes() {
        ready(ProductLine.SPOT);
        add(ProductLine.SPOT, 10, 0, 1000, 7, 8);
        assertThat(
                        fills(ProductLine.SPOT, 8, "604", 9007199254740993L, 1000L, 1000L, 10, null)
                                .count())
                .isEqualTo(1);
        assertThat(fills(ProductLine.SPOT, 8, "604", Long.MAX_VALUE, null, null, 10, null).trades())
                .isEmpty();
        assertThat(fills(ProductLine.SPOT, 8, "604", null, null, 999L, 10, null).trades())
                .isEmpty();
        assertThat(fills(ProductLine.SPOT, 8, "605", null, null, null, 10, null).trades())
                .isEmpty();
        assertThatThrownBy(() -> fills(ProductLine.SPOT, 8, null, null, 1001L, 1000L, 10, null))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }

    @Test
    void privateCursorCannotBeReusedForAnotherUserProductOrFilter() {
        for (var line : ProductLine.values()) {
            ready(line);
            add(line, 10, 0, 1000, 7, 8);
            add(line, 20, 0, 2000, 7, 8);
        }
        var first = fills(ProductLine.SPOT, 7, null, null, null, null, 1, null);
        for (var line : ProductLine.values()) {
            assertThat(fills(line, 7, null, null, null, null, 10, null).trades())
                    .allMatch(v -> v.productLine() == line);
            if (line != ProductLine.SPOT)
                assertThatThrownBy(
                                () -> fills(line, 7, null, null, null, null, 1, first.nextCursor()))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                failure ->
                                        assertThat(failure.getStatusCode().value()).isEqualTo(400));
        }
        assertThatThrownBy(() ->
                        fills(ProductLine.SPOT, 8, null, null, null, null, 1, first.nextCursor()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        fills(ProductLine.SPOT, 7, "604", null, null, null, 1, first.nextCursor()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        fills(
                                ProductLine.SPOT,
                                7,
                                null,
                                Long.MAX_VALUE,
                                null,
                                null,
                                1,
                                first.nextCursor()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        fills(ProductLine.SPOT, 7, null, null, 1L, 3000L, 1, first.nextCursor()))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        String adminCursor = search(ProductLine.SPOT, null, null, null, 1, null, null).nextCursor();
        assertThatThrownBy(() -> fills(ProductLine.SPOT, 7, null, null, null, null, 1, adminCursor))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }

    @Test
    void privateInitializingInvalidAndUnavailableViewsAre503() {
        assertThatThrownBy(() -> fills(ProductLine.SPOT, 7, null, null, null, null, 10, null))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class);
        ready(ProductLine.SPOT);
        add(ProductLine.SPOT, 10, 0, 1000, 7, 8);
        jdbc.update("UPDATE trading_trades SET taker_side='INVALID'");
        assertThatThrownBy(() -> fills(ProductLine.SPOT, 7, null, null, null, null, 10, null))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class);
        jdbc.execute("DROP TABLE trading_trades");
        assertThatThrownBy(() -> fills(ProductLine.SPOT, 7, null, null, null, null, 10, null))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class);
    }

    private JdbcTemplate jdbc;
    private TradeProjectionRepository repository;

    @BeforeEach
    void prepare() {
        String url = System.getenv("INSTRUMENT_TEST_JDBC_URL"),
                user = System.getenv("INSTRUMENT_TEST_DB_USER"),
                password = System.getenv("INSTRUMENT_TEST_DB_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("CREATE SCHEMA trade_query_it");
        jdbc =
                new JdbcTemplate(
                        new DriverManagerDataSource(
                                url + "?currentSchema=trade_query_it", user, password));
        jdbc.execute("CREATE TABLE trading_trades (LIKE public.trading_trades INCLUDING ALL)");
        jdbc.execute(
                "CREATE TABLE core_execution_projection_initialization (LIKE"
                        + " public.core_execution_projection_initialization INCLUDING ALL)");
        repository = new TradeProjectionRepository(JdbcClient.create(jdbc));
    }

    @AfterEach
    void clean() {
        if (jdbc != null) jdbc.execute("DROP SCHEMA trade_query_it CASCADE");
    }

    private void ready(ProductLine line) {
        jdbc.update(
                "INSERT INTO"
                    + " core_execution_projection_initialization(product_line,snapshot_log_position)"
                    + " VALUES (?,32)",
                line.name());
    }

    private void add(
            ProductLine line, long position, int index, long time, long takerUser, long makerUser) {
        jdbc.update(
                """
                INSERT INTO trading_trades(product_line,export_sequence,execution_index,trade_id,taker_order_id,maker_order_id,
                  taker_user_id,maker_user_id,instrument_id,taker_side,taker_position_side,maker_position_side,
                  taker_fee_rate_ppm,maker_fee_rate_ppm,price_ticks,quantity_steps,occurred_at_epoch_ms)
                VALUES (?,?,?,?,?,?,?,?,?,'BUY','NET','NET',500,-100,100,2,?)
                """,
                line.name(),
                position,
                index,
                line + ":" + position + ":1:" + Long.MAX_VALUE + ":" + index,
                Long.MAX_VALUE,
                9007199254740993L,
                takerUser,
                makerUser,
                "604",
                time);
    }

    @Test
    void missingInitializationAndDatabaseFailureAre503RatherThanSuccessfulEmptyLists() {
        assertThatThrownBy(() -> search(ProductLine.OPTION, null, null, null, 10, null, null))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class);
        ready(ProductLine.OPTION);
        jdbc.execute("DROP TABLE trading_trades");
        assertThatThrownBy(() -> search(ProductLine.OPTION, null, null, null, 10, null, null))
                .isInstanceOf(
                        com.surprising.realtime.api.exception.ReadViewUnavailableException.class);
    }

    @Test
    void bothSortDirectionsTraverseEqualTimesAndFullInt64PositionsWithoutDuplicates() {
        ready(ProductLine.OPTION);
        add(ProductLine.OPTION, 10, 0, 1000, 7, 8);
        add(ProductLine.OPTION, 20, 0, 2000, 7, 8);
        add(ProductLine.OPTION, Long.MAX_VALUE, 0, 2000, 7, 8);
        add(ProductLine.OPTION, Long.MAX_VALUE, 1, 2000, 7, 8);
        for (String sort : List.of("eventTime.desc", "eventTime.asc")) {
            var positions = new ArrayList<String>();
            String cursor = null;
            do {
                var page = search(ProductLine.OPTION, null, null, null, 1, cursor, sort);
                page.trades()
                        .forEach(
                                v -> positions.add(v.clusterPosition() + ":" + v.executionIndex()));
                cursor = page.nextCursor();
            } while (cursor != null);
            var expected = List.of("10:0", "20:0", Long.MAX_VALUE + ":0", Long.MAX_VALUE + ":1");
            assertThat(positions)
                    .containsExactlyElementsOf(
                            sort.endsWith("asc") ? expected : expected.reversed());
        }
    }

    @Test
    void userAndOrderMustBelongToTheSameSideAndSelfTradeIsCountedOnlyOnce() {
        ready(ProductLine.OPTION);
        add(ProductLine.OPTION, 10, 0, 1000, 7, 8);
        add(ProductLine.OPTION, 20, 0, 2000, 7, 7);
        assertThat(search(ProductLine.OPTION, 7L, "604", Long.MAX_VALUE, 10, null, null).count())
                .isEqualTo(2);
        assertThat(search(ProductLine.OPTION, 7L, null, 9007199254740993L, 10, null, null).count())
                .isEqualTo(1);
        var maker =
                search(ProductLine.OPTION, 8L, null, 9007199254740993L, 10, null, null)
                        .trades()
                        .getFirst();
        assertThat(maker.makerOrderId()).isEqualTo(9007199254740993L);
        assertThat(maker.makerFeeRatePpm()).isEqualTo(-100);
        assertThat(search(ProductLine.OPTION, 8L, null, Long.MAX_VALUE, 10, null, null).trades())
                .isEmpty();
    }

    @Test
    void sixProductIdentitiesAndFilterScopedCursorsCannotMix() {
        for (var line : ProductLine.values()) {
            ready(line);
            add(line, 10, 0, 1000, 7, 8);
            add(line, 20, 0, 2000, 7, 8);
        }
        var page = search(ProductLine.OPTION, null, null, null, 1, null, null);
        assertThat(page.productLine()).isEqualTo(ProductLine.OPTION);
        for (var line : ProductLine.values())
            assertThat(search(line, null, null, null, 10, null, null).trades())
                    .allMatch(v -> v.productLine() == line);
        for (var line : ProductLine.values())
            if (line != ProductLine.OPTION)
                assertThatThrownBy(() -> search(line, null, null, null, 1, page.nextCursor(), null))
                        .isInstanceOfSatisfying(
                                ResponseStatusException.class,
                                failure ->
                                        assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        search(ProductLine.OPTION, 7L, null, null, 1, page.nextCursor(), null))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        search(ProductLine.OPTION, null, "604", null, 1, page.nextCursor(), null))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
        assertThatThrownBy(() ->
                        search(
                                ProductLine.OPTION,
                                null,
                                null,
                                null,
                                1,
                                page.nextCursor(),
                                "eventTime.asc"))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }

    private com.surprising.trading.order.service.OrderQueryService queryService(ProductLine line) {
        var properties = new com.surprising.trading.order.config.TradingOrderProperties();
        properties.setProductLine(line);
        return new com.surprising.trading.order.service.OrderQueryService(
                properties, null, null, null, repository, null);
    }

    private com.surprising.trading.api.model.TradingApiModels.TradeFillQueryResponse fills(
            ProductLine line,
            long user,
            String instrument,
            Long order,
            Long start,
            Long end,
            int limit,
            String cursor) {
        return new com.surprising.trading.order.controller.TradingController(
                        null, null, queryService(line), null)
                .ownFills(user, null, null, instrument, order, start, end, limit, cursor)
                .getBody();
    }

    private com.surprising.trading.api.model.TradingApiModels.AdminTradeQueryResponse search(
            ProductLine line,
            Long user,
            String instrument,
            Long order,
            int limit,
            String cursor,
            String sort) {
        return new com.surprising.trading.order.controller.AdminTradingController(
                        null, queryService(line), null)
                .trades("1", null, line.name(), user, instrument, order, limit, cursor, sort);
    }
}
