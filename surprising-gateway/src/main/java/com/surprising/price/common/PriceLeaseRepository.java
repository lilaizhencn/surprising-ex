package com.surprising.price.common;

import jakarta.persistence.EntityManager;
import java.time.*;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 共享 {@code price_symbol_leases} 表租约仓储（基于 JPA EntityManager，指数价与标记价共用）。 */
@Repository
public class PriceLeaseRepository {
    private final ObjectProvider<EntityManager> entityManagerProvider;

    public PriceLeaseRepository(ObjectProvider<EntityManager> entityManagerProvider) {
        this.entityManagerProvider = entityManagerProvider;
    }

    @Transactional
    public boolean acquire(
            String module, String instrumentId, String ownerId, Duration leaseDuration) {
        EntityManager entityManager = entityManagerProvider.getObject();
        Instant now = Instant.now();
        Instant leaseUntil = now.plus(leaseDuration);
        List<?> rows =
                entityManager
                        .createNativeQuery(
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
                        .setParameter("module", module)
                        .setParameter("instrumentId", instrumentId)
                        .setParameter("ownerId", ownerId)
                        .setParameter("leaseUntil", leaseUntil)
                        .setParameter("now", now)
                        .getResultList();
        return !rows.isEmpty() && Boolean.TRUE.equals(rows.get(0));
    }
}
