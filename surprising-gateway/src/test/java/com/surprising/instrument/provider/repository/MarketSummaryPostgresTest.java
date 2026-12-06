package com.surprising.instrument.provider.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.instrument.provider.service.MarketSummaryService;
import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "INSTRUMENT_TEST_JDBC_URL", matches = ".+")
class MarketSummaryPostgresTest {
    @Test
    void readsRealOpeningCloseAndQuietWindowWithoutInventingVolume() {
        var source =
                new DriverManagerDataSource(
                        System.getenv("INSTRUMENT_TEST_JDBC_URL"),
                        System.getenv("INSTRUMENT_TEST_DB_USER"),
                        System.getenv("INSTRUMENT_TEST_DB_PASSWORD"));
        var jdbc = JpaSqlOperations.forDataSource(source);
        new TransactionTemplate(new DataSourceTransactionManager(source))
                .executeWithoutResult(tx -> {
                    tx.setRollbackOnly();
                    int id =
                            jdbc.queryForObject(
                                    "SELECT min(instrument_id) FROM instruments", Integer.class);
                    jdbc.update(
                            "DELETE FROM market_candles WHERE instrument_id = ?",
                            String.valueOf(id));
                    jdbc.update(
                            """
                            INSERT INTO market_candles(instrument_id,period,open_time,close_time,
                              open_price,high_price,low_price,close_price,base_volume,quote_volume,trade_count,status,updated_at)
                            VALUES (?,'1m','2026-01-01 00:00Z','2026-01-01 00:01Z',100,100,100,100,9,900,1,'CLOSED',now()),
                                   (?,'1m','2026-01-02 12:00Z','2026-01-02 12:01Z',105,105,105,105,2,210,1,'CLOSED',now())
                            """,
                            String.valueOf(id),
                            String.valueOf(id));
                    var service =
                            new MarketSummaryService(
                                    new MarketSummaryRepository(
                                            JpaSqlOperations.forDataSource(source)));
                    var active =
                            service.summaries(
                                            com.surprising.product.api.ProductLine.SPOT,
                                            List.of(id),
                                            Instant.parse("2026-01-03T00:00:00Z"))
                                    .get(id);
                    assertThat(active.change24h()).isEqualByComparingTo("5");
                    assertThat(active.volume24h()).isEqualByComparingTo("2");
                    assertThat(active.quoteVolume24h()).isEqualByComparingTo("210");
                    var quiet =
                            service.summaries(
                                            com.surprising.product.api.ProductLine.SPOT,
                                            List.of(id),
                                            Instant.parse("2026-01-05T00:00:00Z"))
                                    .get(id);
                    assertThat(quiet.lastPrice()).isEqualByComparingTo("105");
                    assertThat(quiet.change24h()).isZero();
                    assertThat(quiet.volume24h()).isZero();
                    assertThat(quiet.trend()).hasSize(2);
                });
    }

    @Test
    void ambiguousProductIdsAndOpenOrFutureCandlesCannotProduceASummary() {
        var source =
                new DriverManagerDataSource(
                        System.getenv("INSTRUMENT_TEST_JDBC_URL"),
                        System.getenv("INSTRUMENT_TEST_DB_USER"),
                        System.getenv("INSTRUMENT_TEST_DB_PASSWORD"));
        var jdbc = JpaSqlOperations.forDataSource(source);
        new TransactionTemplate(new DataSourceTransactionManager(source))
                .executeWithoutResult(tx -> {
                    tx.setRollbackOnly();
                    jdbc.execute(
                            """
                            CREATE TEMP TABLE instruments(instrument_id int,product_line text) ON COMMIT DROP;
                            CREATE TEMP TABLE market_candles(instrument_id text,period text,open_time timestamptz,
                              close_time timestamptz,open_price numeric,high_price numeric,low_price numeric,
                              close_price numeric,base_volume numeric,quote_volume numeric,status text) ON COMMIT DROP;
                            INSERT INTO instruments VALUES(7,'SPOT'),(7,'LINEAR_PERPETUAL'),(8,'SPOT');
                            INSERT INTO market_candles VALUES
                              ('7','1m','2026-01-02 12:00Z','2026-01-02 12:01Z',100,100,100,100,1,100,'CLOSED'),
                              ('8','1m','2026-01-02 12:00Z','2026-01-02 12:01Z',100,100,100,100,1,100,'CLOSED'),
                              ('8','1m','2026-01-02 23:59Z','2026-01-03 00:00Z',999,999,999,999,999,999,'OPEN'),
                              ('8','1m','2026-01-03 00:00Z','2026-01-03 00:01Z',888,888,888,888,888,888,'CLOSED');
                            """);
                    var service =
                            new MarketSummaryService(
                                    new MarketSummaryRepository(
                                            JpaSqlOperations.forDataSource(source)));
                    var results =
                            service.summaries(
                                    com.surprising.product.api.ProductLine.SPOT,
                                    List.of(7, 8),
                                    Instant.parse("2026-01-03T00:00:00Z"));
                    assertThat(results).containsOnlyKeys(8);
                    assertThat(results.get(8).lastPrice()).isEqualByComparingTo("100");
                    assertThat(results.get(8).volume24h()).isEqualByComparingTo("1");
                });
    }
}
