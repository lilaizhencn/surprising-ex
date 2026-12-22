package com.surprising.account.provider.repository;

import com.surprising.account.api.model.AccountApiModels.AccountType;
import com.surprising.account.api.model.GatewayAccountModels.ProductLedgerEntryResponse;
import com.surprising.account.provider.model.AccountHistoryPageQuery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import com.surprising.trading.api.utils.Guards;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 产品账本单表仓储。
 *
 * <p>仅提供历史投影查询；realtime 的已提交日志导出是现金流水的写入方，不在网关修改账本。
 */
@Repository
public class ProductLedgerRepository {
    private final JdbcClient jdbc;

    public ProductLedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AdminCursorPage.CursorPage<ProductLedgerEntryResponse> page(
            Long userId,
            AccountType accountType,
            String asset,
            String referenceType,
            AccountHistoryPageQuery pageQuery) {
        String normalizedAccountType = Guards.enumName(accountType);
        int safeLimit = pageQuery.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "entry_id", pageQuery.descending());
        AdminCursorPage.Cursor decodedCursor = pageQuery.after();
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(userId);
        args.add(normalizedAccountType);
        args.add(normalizedAccountType);
        args.add(asset);
        args.add(asset);
        args.add(referenceType);
        args.add(referenceType);
        AdminCursorPage.addCursorArgs(args, decodedCursor);
        args.add(safeLimit + 1);
        List<ProductLedgerEntryResponse> rows =
                jdbc.sql(
                                """
                                SELECT entry_id, user_id, account_type, asset, amount_units, balance_after_units,
                                       reference_type, reference_id, reason, instrument_id, created_at
                                  FROM account_product_ledger_entries
                                 WHERE (CAST(? AS text) IS NULL OR user_id = ?)
                                   AND (CAST(? AS text) IS NULL OR account_type = ?)
                                   AND (CAST(? AS text) IS NULL OR asset = ?)
                                   AND (CAST(? AS text) IS NULL OR reference_type = ?) %s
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
                        .query(JdbcRows.mapperFor(ProductLedgerEntryResponse.class))
                        .list();
        return AdminCursorPage.page(
                rows,
                safeLimit,
                sortSpec,
                ProductLedgerEntryResponse::createdAt,
                ProductLedgerEntryResponse::entryId);
    }
}
