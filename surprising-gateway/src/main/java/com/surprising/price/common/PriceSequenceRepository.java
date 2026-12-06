package com.surprising.price.common;

import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 共享 {@code price_symbol_sequences} 表序列号仓储（基于 JPA EntityManager，指数价与标记价共用）。 */
@Repository
public class PriceSequenceRepository {
    private final ObjectProvider<EntityManager> entityManagerProvider;

    public PriceSequenceRepository(ObjectProvider<EntityManager> entityManagerProvider) {
        this.entityManagerProvider = entityManagerProvider;
    }

    @Transactional
    public long next(String module, String instrumentId) {
        EntityManager entityManager = entityManagerProvider.getObject();
        Object result =
                entityManager
                        .createNativeQuery(
                                """
                                INSERT INTO price_symbol_sequences (module, instrument_id, sequence, updated_at)
                                VALUES (:module, :instrumentId, 1, now())
                                ON CONFLICT (module, instrument_id) DO UPDATE SET
                                    sequence = price_symbol_sequences.sequence + 1,
                                    updated_at = now()
                                RETURNING sequence
                                """)
                        .setParameter("module", module)
                        .setParameter("instrumentId", instrumentId)
                        .getSingleResult();
        if (!(result instanceof Number sequence)) {
            throw new IllegalStateException(
                    "Failed to allocate sequence for " + module + ":" + instrumentId);
        }
        return sequence.longValue();
    }
}
