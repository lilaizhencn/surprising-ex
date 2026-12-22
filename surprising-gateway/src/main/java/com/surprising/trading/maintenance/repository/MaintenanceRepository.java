package com.surprising.trading.maintenance.repository;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.maintenance.model.*;
import com.surprising.trading.maintenance.model.MaintenanceModels.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问trading_maintenance_task；动作持久化与任务推进由Service聚合。 */
@Repository
public class MaintenanceRepository {
    private final JdbcClient jdbc;

    public MaintenanceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public MaintenanceTask create(ProductLine line, String admin, MaintenanceCommand request) {
        jdbc.sql(
                        """
                        INSERT INTO trading_maintenance_task(product_line,request_id,instrument_id,user_id,mode,price_ticks,reason,admin_user_id)
                        VALUES(?,?::uuid,?,?,?,?,?,?) ON CONFLICT(product_line,request_id) DO NOTHING
                        """)
                .params(
                        line.name(),
                        request.requestId().toString(),
                        request.instrumentId(),
                        request.userId(),
                        request.mode().name(),
                        request.priceTicks(),
                        request.reason(),
                        admin)
                .update();
        var task =
                jdbc.sql(
                                "SELECT * FROM trading_maintenance_task WHERE product_line=? AND"
                                        + " request_id=?::uuid")
                        .params(line.name(), request.requestId().toString())
                        .query(this::map)
                        .single();
        return task;
    }

    public MaintenanceTask get(ProductLine line, long id, boolean lock) {
        return jdbc.sql(
                        "SELECT * FROM trading_maintenance_task WHERE product_line=? AND id=?"
                                + (lock ? " FOR UPDATE" : ""))
                .params(line.name(), id)
                .query(this::map)
                .optional()
                .orElse(null);
    }

    public MaintenanceTask next(ProductLine line) {
        return jdbc.sql(
                        "SELECT * FROM trading_maintenance_task WHERE product_line=? AND"
                                + " status='RUNNING' ORDER BY updated_at,id LIMIT 1 FOR UPDATE SKIP"
                                + " LOCKED")
                .params(line.name())
                .query(this::map)
                .optional()
                .orElse(null);
    }

    public List<MaintenanceTask> list(ProductLine line, long beforeId) {
        return jdbc.sql(
                        "SELECT * FROM trading_maintenance_task WHERE product_line=? AND (?=0 OR"
                                + " id<?) ORDER BY id DESC LIMIT 50")
                .params(line.name(), beforeId, beforeId)
                .query(this::map)
                .list();
    }

    public void update(
            MaintenanceTask t, String status, String phase, long cursor, int round, String error) {
        jdbc.sql(
                        """
                        UPDATE trading_maintenance_task SET status=?,phase=?,cursor_user_id=?,round_no=?,step=step+1,
                        error=?,updated_at=now() WHERE id=? AND product_line=?
                        """)
                .params(status, phase, cursor, round, error, t.taskId(), t.productLine().name())
                .update();
    }

    public void phase(MaintenanceTask t, String phase) {
        update(t, "RUNNING", phase, t.cursorUserId(), t.roundNo(), null);
    }

    public void block(MaintenanceTask t, String error) {
        // Keep the command identity and the immutable payload on unknown outcomes.
        jdbc.sql(
                        "UPDATE trading_maintenance_task SET"
                                + " status='BLOCKED',error=?,updated_at=now() WHERE id=?")
                .params(error, t.taskId())
                .update();
    }

    public void touch(MaintenanceTask task) {
        jdbc.sql(
                        "UPDATE trading_maintenance_task SET updated_at=now() WHERE id=? AND"
                                + " product_line=?")
                .params(task.taskId(), task.productLine().name())
                .update();
    }

    private MaintenanceTask map(ResultSet r, int row) throws SQLException {
        return new MaintenanceTask(
                r.getString("id"),
                ProductLine.valueOf(r.getString("product_line")),
                new MaintenanceCommand(
                        UUID.fromString(r.getString("request_id")),
                        r.getString("instrument_id"),
                        r.getLong("user_id"),
                        MaintenanceCommand.Mode.valueOf(r.getString("mode")),
                        r.getLong("price_ticks"),
                        r.getString("reason")),
                r.getString("admin_user_id"),
                r.getString("status"),
                r.getString("phase"),
                r.getLong("cursor_user_id"),
                r.getInt("round_no"),
                r.getLong("step"),
                r.getString("error"),
                r.getString("created_at"),
                r.getString("updated_at"));
    }
}
