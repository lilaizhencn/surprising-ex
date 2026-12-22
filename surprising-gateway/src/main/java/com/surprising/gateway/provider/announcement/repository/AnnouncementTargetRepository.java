package com.surprising.gateway.provider.announcement.repository;

import com.surprising.gateway.provider.announcement.model.AnnouncementModels.*;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问gateway_announcement_targets。 */
@Repository
public class AnnouncementTargetRepository {
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public AnnouncementTargetRepository(JdbcTemplate batches) {
        this.batches = batches;
        this.jdbc = JdbcClient.create(batches);
    }

    public List<TargetRow> findFor(List<Long> ids) {
        if (ids.isEmpty()) return List.of();
        return jdbc.sql(
                        "SELECT announcement_id,target_type,target_value FROM"
                            + " gateway_announcement_targets WHERE announcement_id IN (:ids) ORDER"
                            + " BY announcement_id,target_type,target_value")
                .param("ids", ids)
                .query(JdbcRows.mapperFor(TargetRow.class))
                .list();
    }

    public void replace(long id, Content c) {
        jdbc.sql("DELETE FROM gateway_announcement_targets WHERE announcement_id=?")
                .params(id)
                .update();
        var rows = new ArrayList<Object[]>();
        c.productLines().forEach(v -> rows.add(new Object[] {id, "PRODUCT_LINE", v}));
        c.platforms().forEach(v -> rows.add(new Object[] {id, "PLATFORM", v}));
        c.placements().forEach(v -> rows.add(new Object[] {id, "PLACEMENT", v}));
        batches.batchUpdate(
                "INSERT INTO gateway_announcement_targets(announcement_id,target_type,target_value)"
                        + " VALUES (?,?,?)",
                rows);
    }
}
