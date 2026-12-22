package com.surprising.instrument.provider.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.product.api.ProductLine;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;

class InstrumentSingleTableRepositoryTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);

    @Test
    void auditSequenceDoesNotReadCurrentConfiguration() {
        when(jdbcTemplate.query(any(String.class), any(RowMapper.class), any(Object[].class)))
                .thenReturn(java.util.List.of(8L));
        assertThat(new InstrumentChangeLogRepository(JdbcClient.create(jdbcTemplate)).nextId())
                .isEqualTo(8L);
        verify(jdbcTemplate)
                .query(
                        eq("SELECT nextval('instrument_change_log_sequence')"),
                        any(RowMapper.class),
                        any(Object[].class));
    }

    @Test
    void auditPreservesActorReasonAndBeforeAfterValues() {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var client = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, org.mockito.Mockito.RETURNS_SELF);
        when(client.sql(any(String.class))).thenReturn(statement);
        new InstrumentChangeLogRepository(client)
                .append(
                        ProductLine.LINEAR_DELIVERY,
                        1,
                        "BTC-USDT-260327",
                        4L,
                        "operator-7",
                        "maintenance",
                        now,
                        "{\"status\":\"TRADING\"}",
                        "{\"status\":\"HALT\"}");
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(statement).params(args.capture());
        verify(statement).update();
        assertThat(args.getValue())
                .containsExactly(
                        "LINEAR_DELIVERY",
                        1,
                        "BTC-USDT-260327",
                        4L,
                        "operator-7",
                        "maintenance",
                        Timestamp.from(now),
                        "{\"status\":\"TRADING\"}",
                        "{\"status\":\"HALT\"}");
    }
}
