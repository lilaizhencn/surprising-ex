package com.surprising.funding.provider.repository;

import com.surprising.jdbc.JdbcRows;
import java.time.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅负责 price_symbol_leases 表。 */
@Repository
public class FundingLeaseRepository {
    private static final String RATE_MODULE = "funding-rate";
    private final JdbcClient jdbc;

    public FundingLeaseRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean acquire(String instrumentId, String ownerId, Duration leaseDuration) {
        Instant now = Instant.now();
        return jdbc.sql(
                        """
                        INSERT INTO price_symbol_leases (module, instrument_id, owner_id, lease_until, updated_at)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT (module, instrument_id) DO UPDATE SET
                            owner_id = EXCLUDED.owner_id, lease_until = EXCLUDED.lease_until, updated_at = EXCLUDED.updated_at
                        WHERE price_symbol_leases.owner_id = EXCLUDED.owner_id OR price_symbol_leases.lease_until <= EXCLUDED.updated_at
                        RETURNING TRUE\
                        """)
                .params(
                        RATE_MODULE,
                        instrumentId,
                        ownerId,
                        JdbcRows.timestamp(now.plus(leaseDuration)),
                        JdbcRows.timestamp(now))
                .query(Boolean.class)
                .optional()
                .isPresent();
    }
}
