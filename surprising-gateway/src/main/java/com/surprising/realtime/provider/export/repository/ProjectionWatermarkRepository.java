package com.surprising.realtime.provider.export.repository;

import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

/** 仅访问projection_watermarks；Service在同一事务的最后一步推进可见前缀。 */
@Repository
@ConditionalOnProperty(
        prefix = "surprising.trade-export",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class ProjectionWatermarkRepository {
    private final JpaSqlOperations jdbc;

    public ProjectionWatermarkRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public void advanceWatermark(ProductLine product, long exportSequence) {
        jdbc.update(
                "INSERT INTO projection_watermarks(product_line,last_export_sequence) VALUES (?,?)"
                    + " ON CONFLICT (product_line) DO UPDATE SET"
                    + " last_export_sequence=EXCLUDED.last_export_sequence,updated_at=now() WHERE"
                    + " projection_watermarks.last_export_sequence < EXCLUDED.last_export_sequence",
                product,
                exportSequence);
    }
}
