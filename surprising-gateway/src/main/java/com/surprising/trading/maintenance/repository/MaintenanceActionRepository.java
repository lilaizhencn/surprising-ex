package com.surprising.trading.maintenance.repository;

import com.surprising.trading.maintenance.model.*;
import com.surprising.trading.maintenance.model.MaintenanceModels.*;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问trading_maintenance_action；不改变父任务的状态或调度顺序。 */
@Repository
public class MaintenanceActionRepository {
    private final JdbcClient jdbc;

    public MaintenanceActionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void addAction(MaintenanceTask t, String key, String request) {
        jdbc.sql(
                        "INSERT INTO trading_maintenance_action(task_id,action_key,request_json)"
                                + " VALUES(?,?,?) ON CONFLICT DO NOTHING")
                .params(t.taskId(), key, request)
                .update();
    }

    public MaintenanceAction pendingAction(MaintenanceTask t) {
        return jdbc.sql(
                        "SELECT * FROM trading_maintenance_action WHERE task_id=? AND NOT completed"
                                + " ORDER BY action_key LIMIT 1")
                .params(t.taskId())
                .query((r, n) ->
                        new MaintenanceAction(
                                r.getString("action_key"),
                                r.getString("request_json"),
                                r.getString("result_json"),
                                r.getBoolean("completed")))
                .optional()
                .orElse(null);
    }

    public void completeAction(MaintenanceTask t, MaintenanceAction a, String result) {
        jdbc.sql(
                        "UPDATE trading_maintenance_action SET"
                            + " completed=true,result_json=?,updated_at=now() WHERE task_id=? AND"
                            + " action_key=?")
                .params(result, t.taskId(), a.key())
                .update();
    }

    public List<MaintenanceAction> actions(MaintenanceTask t, String afterKey) {
        return jdbc.sql(
                        "SELECT * FROM trading_maintenance_action WHERE task_id=? AND action_key>?"
                                + " ORDER BY action_key LIMIT 50")
                .params(t.taskId(), afterKey)
                .query((r, n) ->
                        new MaintenanceAction(
                                r.getString("action_key"),
                                r.getString("request_json"),
                                r.getString("result_json"),
                                r.getBoolean("completed")))
                .list();
    }
}
