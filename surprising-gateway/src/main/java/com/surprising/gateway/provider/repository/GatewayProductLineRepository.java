package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.GatewayModels.GatewayProductSetting;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅访问 gateway_product_lines；版本比较与更新由同一条 SQL 完成。 */
@Repository
public class GatewayProductLineRepository {
    private static final String COLS =
            "product_line, enabled, version AS configuration_version, updated_by, reason,"
                    + " updated_at";
    private final JdbcClient jdbc;

    public GatewayProductLineRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<GatewayProductSetting> list() {
        return jdbc.sql("SELECT " + COLS + " FROM gateway_product_lines ORDER BY product_line")
                .query(JdbcRows.mapperFor(GatewayProductSetting.class))
                .list();
    }

    public Optional<GatewayProductSetting> enable(
            ProductLine product, long expectedVersion, String admin, String reason) {
        return jdbc.sql(
                        "UPDATE gateway_product_lines SET enabled=true, version=version+1,"
                            + " updated_by=?, reason=?, updated_at=now() WHERE product_line=? AND"
                            + " version=? RETURNING "
                                + COLS)
                .params(admin, reason, JdbcRows.enumName(product), expectedVersion)
                .query(JdbcRows.mapperFor(GatewayProductSetting.class))
                .optional();
    }
}
