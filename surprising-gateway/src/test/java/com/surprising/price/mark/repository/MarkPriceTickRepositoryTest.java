package com.surprising.price.mark.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.surprising.price.api.model.PriceApiModels.*;
import com.surprising.price.mark.model.MarkPriceModels.MarkPriceAuditRecord;
import com.surprising.product.api.ProductLine;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class MarkPriceTickRepositoryTest {

    @Mock private JdbcTemplate jdbcTemplate;

    @Test
    void optionAuditDoesNotInventFundingTime() throws Exception {
        var reference = event();
        var option =
                new MarkPriceEvent(
                        ProductLine.OPTION,
                        reference.instrumentId(),
                        7L,
                        reference.markPriceUnits(),
                        reference.markPriceTicks(),
                        reference.markPrice(),
                        reference.indexPrice(),
                        reference.indexPrice(),
                        reference.price1(),
                        null,
                        null,
                        null,
                        null,
                        BigDecimal.ZERO,
                        null,
                        0,
                        BigDecimal.ZERO,
                        0,
                        reference.clampLow(),
                        reference.clampHigh(),
                        9902L,
                        PriceStatus.HEALTHY,
                        reference.eventTime(),
                        reference.publishedAt());
        var audit =
                new MarkPricePublishedEvent(
                        option, null, null, null, null, BigDecimal.ZERO, 0, option.eventTime());
        new MarkPriceTickRepository(jdbcTemplate)
                .saveBatch(List.of(new MarkPriceAuditRecord(audit, "{}")));
        var setter = ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate).batchUpdate(any(String.class), setter.capture());
        var statement = mock(PreparedStatement.class);
        setter.getValue().setValues(statement, 0);
        verify(statement).setTimestamp(15, null);
    }

    @Test
    void saveBatchPersistsFixedPointResultAndCompleteAuditJson() throws Exception {
        MarkPriceTickRepository repository = new MarkPriceTickRepository(jdbcTemplate);
        when(jdbcTemplate.batchUpdate(any(String.class), any(BatchPreparedStatementSetter.class)))
                .thenReturn(new int[] {1});

        repository.saveBatch(List.of(new MarkPriceAuditRecord(auditEvent(), "{\"result\":{}}")));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<BatchPreparedStatementSetter> setter =
                ArgumentCaptor.forClass(BatchPreparedStatementSetter.class);
        verify(jdbcTemplate).batchUpdate(sql.capture(), setter.capture());
        assertThat(sql.getValue())
                .contains("mark_price_units")
                .contains("mark_price_ticks")
                .contains("calculation_inputs")
                .contains("ON CONFLICT DO NOTHING");

        PreparedStatement statement = mock(PreparedStatement.class);
        setter.getValue().setValues(statement, 0);
        verify(statement).setString(1, ProductLine.LINEAR_PERPETUAL.name());
        verify(statement).setString(2, "1");
        verify(statement).setLong(3, 7L);
        verify(statement).setLong(6, 5_900_000_000_000L);
        verify(statement).setLong(7, 5_900_000L);
        verify(statement).setTimestamp(22, Timestamp.from(auditEvent().result().eventTime()));
        verify(statement).setString(24, "{\"result\":{}}");
        assertThat(setter.getValue().getBatchSize()).isEqualTo(1);
    }

    @Test
    void cleanupDeletesOnlyOneBoundedBatch() throws Exception {
        MarkPriceTickRepository repository = new MarkPriceTickRepository(jdbcTemplate);
        Instant cutoff = Instant.parse("2026-07-14T00:00:00Z");
        when(jdbcTemplate.update(any(org.springframework.jdbc.core.PreparedStatementCreator.class)))
                .thenReturn(250);

        int deleted = repository.deleteBefore(cutoff, 10_000);

        assertThat(deleted).isEqualTo(250);
        var creator =
                ArgumentCaptor.forClass(
                        org.springframework.jdbc.core.PreparedStatementCreator.class);
        verify(jdbcTemplate).update(creator.capture());
        var connection = mock(java.sql.Connection.class);
        var statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(any(String.class))).thenReturn(statement);
        creator.getValue().createPreparedStatement(connection);
        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertThat(sql.getValue()).contains("event_time < ?").contains("LIMIT ?");
        verify(statement).setObject(1, Timestamp.from(cutoff));
        verify(statement).setObject(2, 10_000);
    }

    private static MarkPricePublishedEvent auditEvent() {
        MarkPriceEvent event = event();
        return new MarkPricePublishedEvent(
                event,
                null,
                null,
                null,
                null,
                event.basisAverage(),
                event.basisWindowSeconds(),
                event.eventTime());
    }

    private static MarkPriceEvent event() {
        Instant now = Instant.parse("2026-07-17T00:00:00Z");
        return new MarkPriceEvent(
                ProductLine.LINEAR_PERPETUAL,
                "1",
                7L,
                5_900_000_000_000L,
                5_900_000L,
                new BigDecimal("59000.00"),
                new BigDecimal("59000.00"),
                null,
                new BigDecimal("59000.00"),
                new BigDecimal("59000.00"),
                new BigDecimal("59000.00"),
                new BigDecimal("58999.00"),
                new BigDecimal("59001.00"),
                BigDecimal.ZERO,
                now.plusSeconds(3600),
                3600L,
                BigDecimal.ZERO,
                60L,
                new BigDecimal("58000.00"),
                new BigDecimal("60000.00"),
                9901L,
                PriceStatus.HEALTHY,
                now,
                now);
    }
}
