package com.surprising.gateway.provider.legal.repository;

import com.surprising.gateway.provider.legal.model.LegalModels.*;
import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Repository;

/**
 * Only reads/writes gateway_legal_consents. Repeat confirmation preserves the original timestamp.
 */
@Repository
public class LegalConsentRepository {
    private final JpaSqlOperations jpa;

    public LegalConsentRepository(JpaSqlOperations jpa) {
        this.jpa = jpa;
    }

    public List<Consent> findFor(long userId, List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT revision_id,locale,acknowledged_at FROM gateway_legal_consents WHERE"
                        + " user_id=:userId AND revision_id IN (:ids)",
                Map.of("userId", userId, "ids", ids),
                Consent.class);
    }

    public void insert(long userId, List<Acceptance> documents, Instant now) {
        jpa.batchUpdate(
                "INSERT INTO gateway_legal_consents(user_id,revision_id,locale,acknowledged_at)"
                        + " VALUES (?,?,?,?) ON CONFLICT(user_id,revision_id) DO NOTHING",
                documents.stream()
                        .map(d -> new Object[] {userId, d.revisionId(), d.locale(), now})
                        .toList());
    }
}
