package com.surprising.derivatives.lifecycle.repository;

import com.surprising.derivatives.lifecycle.model.*;
import com.surprising.product.api.ProductLine;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.*;

/** 只访问 lifecycle_business_settings，始终按产品线读取或比较版本更新。 */
@Repository
public class LifecycleBusinessSettingsRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final ObjectReader rules;

    public LifecycleBusinessSettingsRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        rules =
                json.rebuild()
                        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .enable(
                                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .build()
                        .readerFor(LifecycleBusinessSettings.class);
    }

    public void initialize(ProductLine line, LifecycleBusinessSettings initial) {
        jdbc.sql(
                        """
                        INSERT INTO lifecycle_business_settings(product_line,settings,version,updated_by,reason)
                        VALUES (?,?::jsonb,1,'SYSTEM','initial lifecycle business settings') ON CONFLICT DO NOTHING
                        """)
                .params(line.name(), json.writeValueAsString(initial))
                .update();
    }

    public LifecycleSettingsSnapshot find(ProductLine line) {
        return jdbc.sql(
                        "SELECT version,settings,updated_by,reason,updated_at FROM"
                                + " lifecycle_business_settings WHERE product_line=?")
                .params(line.name())
                .query((rs, row) -> decode(rs))
                .single();
    }

    public Optional<LifecycleSettingsSnapshot> save(
            ProductLine line,
            LifecycleBusinessSettings settings,
            long expectedVersion,
            String admin,
            String reason) {
        return jdbc.sql(
                        """
                        UPDATE lifecycle_business_settings SET settings=?::jsonb,version=version+1,updated_by=?,reason=?,updated_at=now()
                        WHERE product_line=? AND version=? RETURNING version,settings,updated_by,reason,updated_at
                        """)
                .params(
                        json.writeValueAsString(settings),
                        admin,
                        reason,
                        line.name(),
                        expectedVersion)
                .query((rs, row) -> decode(rs))
                .optional();
    }

    private LifecycleSettingsSnapshot decode(ResultSet rs) throws SQLException {
        JsonNode root = json.readTree(rs.getString("settings"));
        if (root instanceof tools.jackson.databind.node.ObjectNode rootObj
                && rootObj.get("liquidation") instanceof tools.jackson.databind.node.ObjectNode liq) {
            if (!liq.has("bookAuctionEnabled")) liq.put("bookAuctionEnabled", true);
            if (!liq.has("bookAuctionPriceBandBps")) liq.put("bookAuctionPriceBandBps", 200L);
            if (!liq.has("takeoverAccountUserId")) liq.put("takeoverAccountUserId", 0L);
        }
        return new LifecycleSettingsSnapshot(
                rs.getLong("version"),
                rules.readValue(root),
                rs.getString("updated_by"),
                rs.getString("reason"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
