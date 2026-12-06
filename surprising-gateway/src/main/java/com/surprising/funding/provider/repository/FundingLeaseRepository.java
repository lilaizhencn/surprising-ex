package com.surprising.funding.provider.repository;

import com.surprising.jpa.JpaSqlOperations;
import java.time.*;
import org.springframework.stereotype.Repository;

/** 仅负责 price_symbol_leases 表。 */
@Repository
public class FundingLeaseRepository {
    private static final String RATE_MODULE = "funding-rate";
    private final JpaSqlOperations jdbcTemplate;

    public FundingLeaseRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean acquire(String instrumentId, String ownerId, Duration leaseDuration) {
        Instant now = Instant.now();
        return jdbcTemplate
                .queryOptional(
                        """
                        INSERT INTO price_symbol_leases (module, instrument_id, owner_id, lease_until, updated_at)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT (module, instrument_id) DO UPDATE SET
                            owner_id = EXCLUDED.owner_id, lease_until = EXCLUDED.lease_until, updated_at = EXCLUDED.updated_at
                        WHERE price_symbol_leases.owner_id = EXCLUDED.owner_id OR price_symbol_leases.lease_until <= EXCLUDED.updated_at
                        RETURNING TRUE\
                        """,
                        Boolean.class,
                        RATE_MODULE,
                        instrumentId,
                        ownerId,
                        now.plus(leaseDuration),
                        now)
                .isPresent();
    }
}
