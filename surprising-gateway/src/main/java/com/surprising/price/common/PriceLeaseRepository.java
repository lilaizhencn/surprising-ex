package com.surprising.price.common;

import com.surprising.jdbc.JdbcRows;
import java.time.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 共享 {@code price_symbol_leases} 表租约仓储（基于 JdbcClient，指数价与标记价共用）。 */
@Repository
public class PriceLeaseRepository {
    private final JdbcClient jdbc;

    public PriceLeaseRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public boolean acquire(
            String module, String instrumentId, String ownerId, Duration leaseDuration) {

        Instant now = Instant.now();
        Instant leaseUntil = now.plus(leaseDuration);
        return jdbc.sql(
                        """
                        INSERT INTO price_symbol_leases (module, instrument_id, owner_id, lease_until, updated_at)
                        VALUES (:module, :instrumentId, :ownerId, :leaseUntil, :now)
                        ON CONFLICT (module, instrument_id) DO UPDATE SET
                            owner_id = EXCLUDED.owner_id,
                            lease_until = EXCLUDED.lease_until,
                            updated_at = EXCLUDED.updated_at
                        WHERE price_symbol_leases.owner_id = EXCLUDED.owner_id
                           OR price_symbol_leases.lease_until <= EXCLUDED.updated_at
                        RETURNING TRUE
                        """)
                .param("module", module)
                .param("instrumentId", instrumentId)
                .param("ownerId", ownerId)
                .param("leaseUntil", JdbcRows.timestamp(leaseUntil))
                .param("now", JdbcRows.timestamp(now))
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }
}
