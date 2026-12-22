package com.surprising.instrument.provider.repository;

import static com.surprising.instrument.provider.model.InstrumentProviderModels.InstrumentPageQuery.Sort.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.api.model.InstrumentUpsertRequest;
import com.surprising.instrument.provider.model.InstrumentProviderModels.InstrumentPageQuery;
import com.surprising.product.api.ProductLine;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class InstrumentRepositoryTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final InstrumentRepository repository =
            new InstrumentRepository(JdbcClient.create(jdbcTemplate));

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void listPageReturnsCursorMetadataForCurrentVersions() {
        List<InstrumentResponse> rows =
                List.of(
                        response("ETH-USDT", 2, Instant.parse("2026-01-03T00:00:00Z")),
                        response("BTC-USDT", 3, Instant.parse("2026-01-02T00:00:00Z")),
                        response("ADA-USDT", 1, Instant.parse("2026-01-01T00:00:00Z")));
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn((List) rows);

        InstrumentRepository.InstrumentPage page =
                repository.listPage(
                        ProductLine.LINEAR_PERPETUAL,
                        null,
                        InstrumentStatus.TRADING,
                        new InstrumentPageQuery(2, UPDATED_AT_DESC, null));

        assertThat(page.instruments())
                .extracting(InstrumentResponse::symbol)
                .containsExactly("ETH-USDT", "BTC-USDT");
        assertThat(page.hasMore()).isTrue();
        assertThat(page.nextCursor()).isNotBlank();
        assertThat(page.sort()).isEqualTo("updatedAt.desc");
        assertThat(page.limit()).isEqualTo(2);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), args.capture());
        assertThat(sql.getValue()).contains("ORDER BY i.updated_at DESC, i.symbol DESC LIMIT ?");
        assertThat(args.getValue()).containsExactly("LINEAR_PERPETUAL", "TRADING", 3);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void currentListCanFilterByProductLine() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());

        repository.listPage(
                ProductLine.OPTION, null, null, new InstrumentPageQuery(10, SYMBOL_ASC, null));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), args.capture());
        assertThat(sql.getValue()).contains("contract_type=?");
        assertThat(args.getValue()).containsExactly("VANILLA_OPTION", 11);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void timestampCursorUsesNativeTimeAndSymbolTieBreaker() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class), any(Object[].class)))
                .thenReturn(List.of());
        var time = Instant.parse("2026-01-01T00:00:00.123456Z");
        repository.listPage(
                ProductLine.LINEAR_DELIVERY,
                null,
                null,
                new InstrumentPageQuery(
                        10, UPDATED_AT_ASC, new InstrumentPageQuery.Cursor("BTC-USDT", time)));
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), args.capture());
        assertThat(sql.getValue())
                .contains(
                        "i.updated_at > ?",
                        "i.symbol > ?",
                        "ORDER BY i.updated_at ASC, i.symbol ASC");
        assertThat(args.getValue())
                .containsExactly(
                        "LINEAR_DELIVERY",
                        Timestamp.from(time),
                        Timestamp.from(time),
                        "BTC-USDT",
                        11);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void expiringContractsDueScansCurrentDeliveryAndOptionInstruments() {
        Instant now = Instant.parse("2026-03-27T08:00:00Z");

        repository.expiringContractsDue(ProductLine.LINEAR_DELIVERY, now, 25);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), args.capture());
        assertThat(sql.getValue())
                .contains("i.instrument_type IN ('DELIVERY', 'OPTION')")
                .contains("i.status IN ('PRE_TRADING', 'TRADING', 'HALT')")
                .contains("i.expiry_time <= ?")
                .doesNotContain("instrument_product_current_versions");
        assertThat(args.getValue()).containsExactly(Timestamp.from(now), "LINEAR_DELIVERY", 25);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Test
    void settlingContractsDueScansCurrentSettlingContracts() {
        Instant now = Instant.parse("2026-03-27T08:05:00Z");

        repository.settlingContractsDue(ProductLine.LINEAR_DELIVERY, now, 25);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).query(sql.capture(), any(RowMapper.class), args.capture());
        assertThat(sql.getValue())
                .contains("i.instrument_type IN ('DELIVERY', 'OPTION')")
                .contains("i.status = 'SETTLING'")
                .contains("i.delivery_time <= ?")
                .doesNotContain("instrument_product_current_versions");
        assertThat(args.getValue()).containsExactly(Timestamp.from(now), "LINEAR_DELIVERY", 25);
    }

    @Test
    void insertPersistsExpiringOptionMetadata() {
        Instant expiryTime = Instant.parse("2026-03-27T08:00:00Z");
        Instant deliveryTime = expiryTime.plusSeconds(300);
        InstrumentUpsertRequest request =
                new InstrumentUpsertRequest(
                        null,
                        "BTC-USDT-260327-50000-C",
                        InstrumentType.OPTION,
                        ContractType.VANILLA_OPTION,
                        3,
                        1,
                        1,
                        1_000_000L,
                        1,
                        10_000_000L,
                        100_000L,
                        1L,
                        100_000L,
                        500_000_000L,
                        1_000_000_000_000_000L,
                        10_000L,
                        1,
                        3,
                        List.of("LIMIT"),
                        List.of("GTC", "IOC"),
                        true,
                        true,
                        false,
                        100_000_000L,
                        10_000L,
                        5_000L,
                        200L,
                        500L,
                        500_000_000_000_000L,
                        300_000L,
                        25_000_000_000_000L,
                        0,
                        0L,
                        0L,
                        0L,
                        1_000_000_000_000L,
                        2,
                        expiryTime,
                        deliveryTime,
                        "1",
                        com.surprising.product.api.ProductLine.SPOT,
                        50_000_000_000L,
                        OptionType.CALL,
                        OptionExerciseStyle.EUROPEAN,
                        ContractSettlementMethod.CASH,
                        InstrumentStatus.PRE_TRADING,
                        null,
                        List.of(),
                        List.of(
                                new IndexSourceConfig(
                                        "A",
                                        true,
                                        "https://example.com",
                                        "/ticker",
                                        "BTCUSDT",
                                        "BINANCE_BOOK_TICKER",
                                        "USDT",
                                        "USDT",
                                        null,
                                        null,
                                        null,
                                        "DISCOUNT",
                                        "MULTIPLY",
                                        500_000L,
                                        false,
                                        null,
                                        null,
                                        null,
                                        1_000_000L)));

        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);
        new InstrumentRepository(client)
                .saveCurrent(
                        1,
                        "BTC-USDT-260327-50000-C",
                        2L,
                        2L,
                        request,
                        Instant.parse("2026-01-01T00:00:00Z"));

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(statement).params(args.capture());
        verify(statement).update();
        assertThat(args.getValue())
                .contains(
                        Timestamp.from(expiryTime),
                        Timestamp.from(deliveryTime),
                        1,
                        "SPOT",
                        50_000_000_000L,
                        "CALL",
                        "EUROPEAN",
                        "CASH");
    }

    private InstrumentResponse response(String symbol, long version, Instant updatedAt) {
        return new InstrumentResponse(
                1,
                3,
                1,
                1,
                1,
                symbol,
                version,
                InstrumentType.PERPETUAL,
                ContractType.LINEAR_PERPETUAL,
                "BTC",
                "USDT",
                "USDT",
                1_000_000L,
                "USDT",
                100L,
                1L,
                1L,
                1_000_000L,
                1L,
                1_000_000_000L,
                1L,
                2,
                0,
                List.of("LIMIT", "MARKET"),
                List.of("GTC", "IOC"),
                true,
                true,
                true,
                100_000_000L,
                10_000L,
                5_000L,
                200L,
                500L,
                1_000_000_000L,
                300_000L,
                250_000_000L,
                8,
                100L,
                3_000L,
                -3_000L,
                10_000_000L,
                3,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                InstrumentStatus.TRADING,
                updatedAt,
                updatedAt.minusSeconds(60),
                updatedAt,
                List.of(),
                List.of());
    }
}
