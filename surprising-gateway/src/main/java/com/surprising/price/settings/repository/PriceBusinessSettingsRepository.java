package com.surprising.price.settings.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.price.settings.model.*;
import com.surprising.product.api.ProductLine;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.*;

/** 只访问 price_business_settings；JSON 编解码限于此持久化边界。 */
@Repository
public class PriceBusinessSettingsRepository {
    private final JpaSqlOperations jdbc;
    private final ObjectMapper json;
    private final ObjectReader settingsReader;

    public PriceBusinessSettingsRepository(JpaSqlOperations jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.settingsReader =
                json.rebuild()
                        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                        .enable(
                                DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                                DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES,
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                        .build()
                        .readerFor(PriceBusinessSettings.class);
    }

    public void initialize(ProductLine line, PriceBusinessSettings initial) {
        jdbc.update(
                "INSERT INTO"
                    + " price_business_settings(product_line,settings,version,updated_by,reason)"
                    + " VALUES (?,?::jsonb,1,'SYSTEM','initial price settings') ON CONFLICT DO"
                    + " NOTHING",
                line,
                json.writeValueAsString(initial));
    }

    public PriceSettingsSnapshot find(ProductLine line) {
        return jdbc.queryForObject(
                "SELECT version,settings,updated_by,reason,updated_at FROM price_business_settings"
                        + " WHERE product_line=?",
                (rs, row) -> decode(rs),
                line);
    }

    public Optional<PriceSettingsSnapshot> save(
            ProductLine line,
            PriceBusinessSettings settings,
            long expectedVersion,
            String admin,
            String reason) {
        return jdbc.queryOptional(
                "UPDATE price_business_settings SET"
                    + " settings=?::jsonb,version=version+1,updated_by=?,reason=?,updated_at=now()"
                    + " WHERE product_line=? AND version=? RETURNING"
                    + " version,settings,updated_by,reason,updated_at",
                (rs, row) -> decode(rs),
                json.writeValueAsString(settings),
                admin,
                reason,
                line,
                expectedVersion);
    }

    private PriceSettingsSnapshot decode(ResultSet rs) throws SQLException {
        return new PriceSettingsSnapshot(
                rs.getLong("version"),
                settingsReader.readValue(rs.getString("settings")),
                rs.getString("updated_by"),
                rs.getString("reason"),
                rs.getTimestamp("updated_at").toInstant());
    }
}
