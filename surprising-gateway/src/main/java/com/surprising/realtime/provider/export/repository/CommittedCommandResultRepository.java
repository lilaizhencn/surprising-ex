package com.surprising.realtime.provider.export.repository;

import com.surprising.aeron.protocol.export.CoreExportModels.CommittedCommandResult;
import com.surprising.product.api.ProductLine;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 仅访问trading_command_results，按 (product_line, command_id) 幂等写入命令回执。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CommittedCommandResultRepository {
    private final JdbcTemplate batches;
    private final ObjectMapper json = new ObjectMapper();

    public CommittedCommandResultRepository(JdbcTemplate batches) {
        this.batches = batches;
    }

    public void persistCommandResults(
            ProductLine product, Map<UUID, CommittedCommandResult> receipts) {
        if (receipts.isEmpty()) return;
        batches.batchUpdate(
                """
                INSERT INTO trading_command_results(product_line,command_id,user_id,command_type,client_order_id,instrument_id,
                  command_status,result_code,applied_command_count,cluster_position,occurred_at_epoch_ms,cancel_batch_results)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT (product_line,command_id) DO NOTHING\
                """,
                receipts.values(),
                256,
                (s, r) -> {
                    s.setString(1, product.name());
                    s.setObject(2, r.commandId());
                    s.setLong(3, r.userId());
                    s.setString(4, r.commandType().name());
                    s.setString(5, r.clientOrderId());
                    s.setString(6, r.instrumentId());
                    s.setString(7, r.status().name());
                    s.setString(8, r.code().name());
                    s.setLong(9, r.appliedCommandCount());
                    s.setLong(10, r.clusterPosition());
                    s.setLong(11, r.occurredAt());
                    s.setString(
                            12,
                            r.cancelResults().isEmpty()
                                    ? null
                                    : json.writeValueAsString(r.cancelResults()));
                });
    }
}
