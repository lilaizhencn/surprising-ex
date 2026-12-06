package com.surprising.jpa;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JpaSqlOperationsRecordMapperTest {

    enum SampleStatus {
        ACTIVE,
        FROZEN
    }

    record SampleRow(
            long userId,
            String displayName,
            SampleStatus status,
            Instant createdAt,
            BigDecimal amount,
            UUID traceId,
            boolean enabled) {}

    @Test
    void mapsSnakeCaseColumnsAndTypesToRecord() throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(7);
        String[] labels = {
            "user_id", "display_name", "status", "created_at", "amount", "trace_id", "enabled"
        };
        for (int i = 0; i < labels.length; i++) {
            when(meta.getColumnLabel(i + 1)).thenReturn(labels[i]);
        }

        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");
        when(rs.getObject(1)).thenReturn(42L);
        when(rs.getObject(2)).thenReturn("alice");
        when(rs.getString(2)).thenReturn("alice");
        when(rs.getObject(3)).thenReturn("ACTIVE");
        when(rs.getObject(4)).thenReturn(Timestamp.from(now));
        when(rs.getTimestamp(4)).thenReturn(Timestamp.from(now));
        when(rs.getObject(5)).thenReturn(new BigDecimal("12.34"));
        when(rs.getBigDecimal(5)).thenReturn(new BigDecimal("12.34"));
        when(rs.getObject(6)).thenReturn(id.toString());
        when(rs.getObject(7)).thenReturn(Boolean.TRUE);
        when(rs.getBoolean(7)).thenReturn(true);

        SampleRow row = JpaSqlOperations.mapperFor(SampleRow.class).mapRow(rs, 0);
        assertThat(row.userId()).isEqualTo(42L);
        assertThat(row.displayName()).isEqualTo("alice");
        assertThat(row.status()).isEqualTo(SampleStatus.ACTIVE);
        assertThat(row.createdAt()).isEqualTo(now);
        assertThat(row.amount()).isEqualByComparingTo("12.34");
        assertThat(row.traceId()).isEqualTo(id);
        assertThat(row.enabled()).isTrue();
    }
}
