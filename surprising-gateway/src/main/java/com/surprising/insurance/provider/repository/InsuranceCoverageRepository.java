package com.surprising.insurance.provider.repository;

import com.surprising.insurance.api.model.InsuranceModels.InsuranceCoverageResponse;
import com.surprising.insurance.provider.model.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅负责 insurance_deficit_coverages 表。 */
@Repository
public class InsuranceCoverageRepository {
    private final JdbcClient jdbc;

    public InsuranceCoverageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertCompleted(
            long coverageId,
            String accountType,
            CoreLiquidationProjection deficit,
            long coveredUnits,
            long remainingDeficit,
            Instant now) {
        String cmdId = "AERON:" + deficit.liquidationId();
        int inserted =
                jdbc.sql(
                                """
                                INSERT INTO insurance_deficit_coverages (
                                    coverage_id, account_type, user_id, asset, requested_units, covered_units,
                                    remaining_deficit_units, reserve_command_id, finalize_command_id,
                                    status, reason, completed_at, created_at, updated_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'AERON_LIQUIDATION_COVERAGE', ?, ?, ?)
                                ON CONFLICT (finalize_command_id) DO NOTHING\
                                """)
                        .params(
                                coverageId,
                                accountType,
                                deficit.userId(),
                                deficit.asset(),
                                deficit.deficitUnits(),
                                coveredUnits,
                                remainingDeficit,
                                cmdId,
                                cmdId,
                                remainingDeficit == 0 ? "COVERED" : "PARTIALLY_COVERED",
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now),
                                JdbcRows.timestamp(now))
                        .update();
        Guards.rejectStateIf(
                inserted != 0 && inserted != 1, "failed to write Aeron insurance coverage audit");
    }

    public AdminCursorPage.CursorPage<InsuranceCoverageResponse> page(
            String accountType, Long userId, String asset, InsuranceHistoryPageQuery query) {
        int safeLimit = query.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "coverage_id", query.descending());
        AdminCursorPage.Cursor decodedCursor =
                query.afterTime() == null
                        ? null
                        : new AdminCursorPage.Cursor(query.afterTime(), query.afterId());
        List<Object> args = new ArrayList<>();
        args.add(accountType);
        args.add(userId);
        args.add(userId);
        args.add(asset);
        args.add(asset);
        AdminCursorPage.addCursorArgs(args, decodedCursor);
        args.add(safeLimit + 1);
        List<InsuranceCoverageResponse> rows =
                jdbc.sql(
                                """
                                SELECT * FROM insurance_deficit_coverages
                                 WHERE account_type = ? AND (CAST(? AS text) IS NULL OR user_id = ?) AND (CAST(? AS text) IS NULL OR asset = ?) %s
                                 ORDER BY %s %s, %s %s LIMIT ?\
                                """
                                        .formatted(
                                                AdminCursorPage.seekCondition(
                                                        sortSpec, decodedCursor),
                                                sortSpec.column(),
                                                sortSpec.directionSql(),
                                                sortSpec.idColumn(),
                                                sortSpec.directionSql()))
                        .params(JdbcRows.parameters(args.toArray()))
                        .query(JdbcRows.mapperFor(InsuranceCoverageResponse.class))
                        .list();
        return AdminCursorPage.page(
                rows,
                safeLimit,
                sortSpec,
                InsuranceCoverageResponse::createdAt,
                InsuranceCoverageResponse::coverageId);
    }
}
