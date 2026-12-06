package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cOrderEvent;
import com.surprising.jpa.JpaSqlOperations;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 只访问 c2c_order_events；由订单Service在状态变更的同一事务中追加时间线。 */
@Repository
public class C2cOrderEventRepository {
    private final JpaSqlOperations jdbc;
    private final ObjectMapper json;

    public C2cOrderEventRepository(JpaSqlOperations jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<C2cOrderEvent> forOrder(UUID orderId) {
        return jdbc.query(
                "SELECT * FROM c2c_order_events WHERE order_id=? ORDER BY event_id LIMIT 200",
                this::read,
                orderId);
    }

    public void append(UUID orderId, Long actor, String type, Map<String, ?> details) {
        jdbc.update(
                "INSERT INTO c2c_order_events(order_id, actor_user_id, event_type, details)"
                        + " VALUES(?, ?, ?, ?::jsonb)",
                orderId,
                actor,
                type,
                json.writeValueAsString(details));
    }

    public List<C2cOrderEvent> after(UUID order, long after, int count) {
        return jdbc.query(
                "SELECT * FROM c2c_order_events WHERE order_id=? AND event_id>? ORDER BY event_id"
                        + " LIMIT ?",
                this::read,
                order,
                after,
                count);
    }

    public boolean exists(UUID order, long id) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM c2c_order_events WHERE order_id=? AND"
                                + " event_id=?)",
                        Boolean.class,
                        order,
                        id));
    }

    private C2cOrderEvent read(ResultSet r, int n) throws SQLException {
        return new C2cOrderEvent(
                r.getLong("event_id"),
                JpaSqlOperations.getNullableLong(r, "actor_user_id"),
                r.getString("event_type"),
                json.readTree(r.getString("details")),
                JpaSqlOperations.toInstant(r, "created_at"));
    }
}
