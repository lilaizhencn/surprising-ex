package com.surprising.price.common;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 共享 {@code price_symbol_sequences} 表序列号仓储（基于 JdbcClient，指数价与标记价共用）。 */
@Repository
public class PriceSequenceRepository {
    private final JdbcClient jdbc;

    public PriceSequenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public long next(String module, String instrumentId) {

        return jdbc.sql(
                        """
                        INSERT INTO price_symbol_sequences (module, instrument_id, sequence, updated_at)
                        VALUES (:module, :instrumentId, 1, now())
                        ON CONFLICT (module, instrument_id) DO UPDATE SET
                            sequence = price_symbol_sequences.sequence + 1,
                            updated_at = now()
                        RETURNING sequence
                        """)
                .param("module", module)
                .param("instrumentId", instrumentId)
                .query(Long.class)
                .single();
    }
}
