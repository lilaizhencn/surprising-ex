package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cOrderEvent;
import com.surprising.jdbc.JdbcRows;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 只访问 c2c_order_events；由订单Service在状态变更的同一事务中追加时间线。 */
@Repository
@RequiredArgsConstructor
public class C2cOrderEventRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public List<C2cOrderEvent> forOrder(UUID orderId) {
        return jdbc.sql(
                        "SELECT * FROM c2c_order_events WHERE order_id=? ORDER BY event_id LIMIT"
                                + " 200")
                .params(orderId)
                .query(this::read)
                .list();
    }

    public void append(UUID orderId, Long actor, String type, Map<String, ?> details) {
        jdbc.sql(
                        "INSERT INTO c2c_order_events(order_id, actor_user_id, event_type, details)"
                                + " VALUES(?, ?, ?, ?::jsonb)")
                .params(orderId, actor, type, json.writeValueAsString(details))
                .update();
    }

    public List<C2cOrderEvent> after(UUID order, long after, int count) {
        return jdbc.sql(
                        "SELECT * FROM c2c_order_events WHERE order_id=? AND event_id>? ORDER BY"
                                + " event_id LIMIT ?")
                .params(order, after, count)
                .query(this::read)
                .list();
    }

    public boolean exists(UUID order, long id) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_order_events WHERE order_id=? AND"
                                        + " event_id=?)")
                        .params(order, id)
                        .query(Boolean.class)
                        .single());
    }

    public boolean hasEventType(UUID order, String eventType) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_order_events WHERE order_id=? AND"
                                        + " event_type=?)")
                        .params(order, eventType)
                        .query(Boolean.class)
                        .single());
    }

    public Set<UUID> orderIdsWithEventType(Collection<UUID> orderIds, String eventType) {
        if (orderIds == null || orderIds.isEmpty()) return Set.of();
        return new HashSet<>(
                jdbc.sql(
                                "SELECT DISTINCT order_id FROM c2c_order_events WHERE order_id IN"
                                        + " (:ids) AND event_type = :type")
                        .param("ids", orderIds)
                        .param("type", eventType)
                        .query(UUID.class)
                        .list());
    }

    private C2cOrderEvent read(ResultSet r, int n) throws SQLException {
        return new C2cOrderEvent(
                r.getLong("event_id"),
                JdbcRows.getNullableLong(r, "actor_user_id"),
                r.getString("event_type"),
                json.readTree(r.getString("details")),
                JdbcRows.toInstant(r, "created_at"));
    }
}
