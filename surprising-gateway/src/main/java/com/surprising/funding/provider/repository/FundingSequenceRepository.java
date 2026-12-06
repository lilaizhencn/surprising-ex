package com.surprising.funding.provider.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import org.springframework.stereotype.Repository;

/** 仅负责 price_symbol_sequences 表。 */
@Repository
public class FundingSequenceRepository {
    private static final String RATE_MODULE = "funding-rate";
    private final JpaSqlOperations jdbcTemplate;

    public FundingSequenceRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public long next(String instrumentId) {
        Long value =
                jdbcTemplate.queryForObject(
                        """
                        INSERT INTO price_symbol_sequences (module, instrument_id, sequence, updated_at) VALUES (?, ?, 1, now())
                        ON CONFLICT (module, instrument_id) DO UPDATE SET sequence = price_symbol_sequences.sequence + 1, updated_at = now()
                        RETURNING sequence\
                        """,
                        Long.class,
                        RATE_MODULE,
                        instrumentId);
        Guards.rejectStateIf(
                value == null,
                () -> "failed to allocate funding-rate sequence for " + instrumentId);
        return value;
    }
}
