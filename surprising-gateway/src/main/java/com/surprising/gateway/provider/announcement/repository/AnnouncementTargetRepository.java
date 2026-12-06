package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import com.surprising.jpa.JpaSqlOperations;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只访问gateway_announcement_targets。 */
@Repository
public class AnnouncementTargetRepository {
    private final JpaSqlOperations jpa;

    public AnnouncementTargetRepository(JpaSqlOperations jpa) {
        this.jpa = jpa;
    }

    public List<TargetRow> findFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jpa.query(
                "SELECT announcement_id,target_type,target_value FROM gateway_announcement_targets"
                        + " WHERE announcement_id IN (:ids) ORDER BY"
                        + " announcement_id,target_type,target_value",
                Map.of("ids", ids),
                TargetRow.class);
    }

    public void replace(long id, Content c) {
        jpa.update("DELETE FROM gateway_announcement_targets WHERE announcement_id=?", id);
        var rows = new ArrayList<Object[]>();
        c.productLines().forEach(v -> rows.add(new Object[] {id, "PRODUCT_LINE", v}));
        c.platforms().forEach(v -> rows.add(new Object[] {id, "PLATFORM", v}));
        c.placements().forEach(v -> rows.add(new Object[] {id, "PLACEMENT", v}));
        jpa.batchUpdate(
                "INSERT INTO gateway_announcement_targets(announcement_id,target_type,target_value)"
                        + " VALUES (?,?,?)",
                rows);
    }
}
