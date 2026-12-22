package com.surprising.funding.provider.repository;

import com.surprising.trading.api.utils.Guards;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅负责 price_symbol_sequences 表。 */
@Repository
public class FundingSequenceRepository {
    private static final String RATE_MODULE = "funding-rate";
    private final JdbcClient jdbc;

    public FundingSequenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public long next(String instrumentId) {
        Long value =
                jdbc.sql(
                                """
                                INSERT INTO price_symbol_sequences (module, instrument_id, sequence, updated_at) VALUES (?, ?, 1, now())
                                ON CONFLICT (module, instrument_id) DO UPDATE SET sequence = price_symbol_sequences.sequence + 1, updated_at = now()
                                RETURNING sequence\
                                """)
                        .params(RATE_MODULE, instrumentId)
                        .query(Long.class)
                        .single();
        Guards.rejectStateIf(
                value == null,
                () -> "failed to allocate funding-rate sequence for " + instrumentId);
        return value;
    }
}
