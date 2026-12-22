package com.surprising.account.provider.repository;

import com.surprising.account.api.model.GatewayAccountModels.AccountLedgerEntryResponse;
import com.surprising.account.provider.model.AccountHistoryPageQuery;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.AdminCursorPage;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 基础账户账本单表查询仓储。
 *
 * <p>资金命令不再调用该仓储写入。在线 reducer 的终态由产品账本异步投影器处理；该表只提供 账户历史查询，避免形成第二套事实流。
 */
@Repository
public class AccountLedgerRepository {
    private final JdbcClient jdbc;

    public AccountLedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public AdminCursorPage.CursorPage<AccountLedgerEntryResponse> page(
            Long userId, String asset, String referenceType, AccountHistoryPageQuery pageQuery) {
        int safeLimit = pageQuery.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "entry_id", pageQuery.descending());
        AdminCursorPage.Cursor decodedCursor = pageQuery.after();
        List<Object> args = new ArrayList<>();
        args.add(userId);
        args.add(userId);
        args.add(asset);
        args.add(asset);
        args.add(referenceType);
        args.add(referenceType);
        AdminCursorPage.addCursorArgs(args, decodedCursor);
        args.add(safeLimit + 1);
        List<AccountLedgerEntryResponse> rows =
                jdbc.sql(
                                """
                                SELECT entry_id, user_id, asset, amount_units, balance_after_units, reference_type,
                                       reference_id, reason, trade_id, order_id, instrument_id, fee_rate_ppm, created_at
                                  FROM account_ledger_entries
                                 WHERE (CAST(? AS text) IS NULL OR user_id = ?)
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
                        .query(JdbcRows.mapperFor(AccountLedgerEntryResponse.class))
                        .list();
        return AdminCursorPage.page(
                rows,
                safeLimit,
                sortSpec,
                AccountLedgerEntryResponse::createdAt,
                AccountLedgerEntryResponse::entryId);
    }
}
