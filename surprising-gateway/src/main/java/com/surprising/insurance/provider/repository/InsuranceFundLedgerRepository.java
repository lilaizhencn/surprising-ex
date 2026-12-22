package com.surprising.insurance.provider.repository;

import com.surprising.insurance.api.model.InsuranceModels.InsuranceFundLedgerResponse;
import com.surprising.insurance.provider.model.InsuranceHistoryPageQuery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 仅负责 insurance_fund_ledger 表。 */
@Repository
public class InsuranceFundLedgerRepository {
    private final JdbcClient jdbc;

    public InsuranceFundLedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public boolean insert(
            long entryId,
            String accountType,
            String asset,
            long amountUnits,
            long balanceAfterUnits,
            String referenceType,
            String referenceId,
            String reason,
            Instant now) {
        return jdbc.sql(
                                """
                                INSERT INTO insurance_fund_ledger (
                                    entry_id, account_type, asset, amount_units, balance_after_units,
                                    reference_type, reference_id, reason, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                                ON CONFLICT (reference_type, reference_id, account_type, asset) DO NOTHING\
                                """)
                        .params(
                                entryId,
                                accountType,
                                asset,
                                amountUnits,
                                balanceAfterUnits,
                                referenceType,
                                referenceId,
                                reason,
                                JdbcRows.timestamp(now))
                        .update()
                == 1;
    }

    public AdminCursorPage.CursorPage<InsuranceFundLedgerResponse> page(
            String accountType, String asset, InsuranceHistoryPageQuery query) {
        int safeLimit = query.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "entry_id", query.descending());
        AdminCursorPage.Cursor decodedCursor =
                query.afterTime() == null
                        ? null
                        : new AdminCursorPage.Cursor(query.afterTime(), query.afterId());
        List<Object> args = new ArrayList<>();
        args.add(accountType);
        args.add(asset);
        args.add(asset);
        AdminCursorPage.addCursorArgs(args, decodedCursor);
        args.add(safeLimit + 1);
        List<InsuranceFundLedgerResponse> rows =
                jdbc.sql(
                                """
                                SELECT * FROM insurance_fund_ledger
                                 WHERE account_type = ? AND (CAST(? AS text) IS NULL OR asset = ?) %s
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
                        .query(JdbcRows.mapperFor(InsuranceFundLedgerResponse.class))
                        .list();
        return AdminCursorPage.page(
                rows,
                safeLimit,
                sortSpec,
                InsuranceFundLedgerResponse::createdAt,
                InsuranceFundLedgerResponse::entryId);
    }
}
