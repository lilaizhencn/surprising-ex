package com.surprising.realtime.provider.export;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.export.CoreExportModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import com.surprising.realtime.provider.export.service.CommittedOrderProjectionService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfEnvironmentVariable(named = "INSTRUMENT_TEST_JDBC_URL", matches = ".+")
class CommittedLiquidationProjectionPostgresTest {
    private JpaSqlOperations admin, jdbc;
    private String schema;
    private CommittedOrderProjectionService orders;
    private static final ProductLine LINE = ProductLine.LINEAR_PERPETUAL;

    @BeforeEach
    void setup() throws Exception {
        String url = System.getenv("INSTRUMENT_TEST_JDBC_URL"),
                user = System.getenv("INSTRUMENT_TEST_DB_USER"),
                password = System.getenv("INSTRUMENT_TEST_DB_PASSWORD");
        admin = JpaSqlOperations.forDataSource(new DriverManagerDataSource(url, user, password));
        schema = "liquidation_projection_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var source =
                new DriverManagerDataSource(
                        url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                        user,
                        password);
        jdbc = JpaSqlOperations.forDataSource(source);
        String init = Files.readString(Path.of("../..", "init.sql"));
        for (String table : List.of("trading_liquidations", "projection_watermarks")) {
            int start = init.indexOf("CREATE TABLE IF NOT EXISTS " + table + " (");
            jdbc.execute(init.substring(start, init.indexOf("\n);", start) + 3));
        }
        orders = ProjectionTestFixtures.orders(jdbc, new DataSourceTransactionManager(source));
    }

    @AfterEach
    void cleanup() {
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void latestFactsPreserveActualFeeAndTimeAcrossDuplicateAndOlderReplay() {
        var planned = change(LINE, 32, 0, 0, "PLANNED");
        var executed = change(LINE, 64, 95, 5, "ADL_REQUIRED");
        persist(planned, 0);
        persist(executed, 1);
        persist(executed, 1);
        persist(planned, 1);
        var row = jdbc.queryForMap("SELECT * FROM trading_liquidations");
        assertThat(row.get("execution_price_ticks")).isEqualTo(95L);
        assertThat(row.get("liquidation_fee_rate_ppm")).isEqualTo(100_000L);
        assertThat(row.get("liquidation_fee_units")).isEqualTo(5L);
        assertThat(row.get("cluster_position")).isEqualTo(64L);
        assertThat(row.get("updated_at_epoch_ms")).isEqualTo(1_700_000_000_064L);
        assertThat(row.get("margin_mode")).isEqualTo("ISOLATED");
        assertThat(row.get("status")).isEqualTo("ADL_REQUIRED");
    }

    @Test
    void samePositionConflictRollsBackWatermarkAndNeverRewritesCollectedFees() {
        persist(change(LINE, 64, 95, 5, "ADL_REQUIRED"), 1);
        assertThatThrownBy(() -> persist(change(LINE, 64, 95, 6, "ADL_REQUIRED"), 2))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("conflicting");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT liquidation_fee_units FROM trading_liquidations",
                                Long.class))
                .isEqualTo(5);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT last_export_sequence FROM projection_watermarks",
                                Long.class))
                .isEqualTo(1);
    }

    private void persist(LiquidationChange change, long watermark) {
        orders.persist(
                LINE, List.of(), List.of(), watermark, List.of(), List.of(change), List.of());
    }

    private LiquidationChange change(
            ProductLine line, long position, long price, long fee, String status) {
        return new LiquidationChange(
                new LiquidationOrder(
                        7,
                        42,
                        "73",
                        line.contractTypeCode(),
                        "USDT",
                        CoreMarginMode.ISOLATED,
                        CorePositionSide.NET,
                        1,
                        10,
                        10,
                        price,
                        price == 0 ? 0 : 100_000,
                        fee,
                        status),
                position,
                1_700_000_000_000L + position);
    }
}
