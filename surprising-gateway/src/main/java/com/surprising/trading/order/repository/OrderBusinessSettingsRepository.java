package com.surprising.trading.order.repository;

import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.order.model.OrderDomainModels.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/** 仅访问 order_business_settings；所有查询与 CAS 更新均限定产品线。 */
@Repository
@RequiredArgsConstructor
public class OrderBusinessSettingsRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public void initialize(ProductLine line, OrderBusinessSettings initial) {
        jdbc.sql(
                        "INSERT INTO"
                            + " order_business_settings(product_line,settings,version,updated_by,reason)"
                            + " VALUES (?,?::jsonb,1,'SYSTEM','initial order settings') ON CONFLICT"
                            + " DO NOTHING")
                .params(JdbcRows.enumName(line), json.writeValueAsString(initial))
                .update();
    }

    public OrderSettingsSnapshot find(ProductLine line) {
        return jdbc.sql("SELECT * FROM order_business_settings WHERE product_line=?")
                .params(JdbcRows.enumName(line))
                .query((rs, n) -> decode(rs))
                .single();
    }

    public Optional<OrderSettingsSnapshot> save(
            ProductLine line,
            OrderBusinessSettings settings,
            long expectedVersion,
            String admin,
            String reason) {
        return jdbc.sql(
                        "UPDATE order_business_settings SET"
                            + " settings=?::jsonb,version=version+1,updated_by=?,reason=?,updated_at=now()"
                            + " WHERE product_line=? AND version=? RETURNING *")
                .params(
                        json.writeValueAsString(settings),
                        admin,
                        reason,
                        JdbcRows.enumName(line),
                        expectedVersion)
                .query((rs, n) -> decode(rs))
                .optional();
    }

    private OrderSettingsSnapshot decode(ResultSet rs) throws SQLException {
        return new OrderSettingsSnapshot(
                rs.getLong("version"),
                json.readValue(rs.getString("settings"), OrderBusinessSettings.class),
                rs.getString("updated_by"),
                rs.getString("reason"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
