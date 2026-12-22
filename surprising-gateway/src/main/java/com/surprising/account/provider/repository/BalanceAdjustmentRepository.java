package com.surprising.account.provider.repository;

import com.surprising.account.api.model.AccountApiModels.AccountType;
import com.surprising.account.api.model.GatewayAccountModels.AdminBalanceAdjustmentRecord;
import com.surprising.account.provider.exception.AccountCommandRejectedException;
import com.surprising.account.provider.model.AccountHistoryPageQuery;
import com.surprising.aeron.protocol.CoreResultCode;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.*;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

/** 只访问 account_balance_adjustments；请求先持久化，原始事后余额和时间由已提交回放补齐。 */
@Repository
public class BalanceAdjustmentRepository {
    private final JdbcClient jdbc;

    public BalanceAdjustmentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void prepare(
            ProductLine product,
            UUID commandId,
            String adjustmentKind,
            Long adminUserId,
            String adminUsername,
            long userId,
            String asset,
            long amountUnits,
            String referenceId,
            String reason) {
        Guards.rejectIf(
                product == null
                        || commandId == null
                        || userId <= 0
                        || (adminUserId != null && adminUserId <= 0)
                        || (!"BASIC".equals(adjustmentKind) && !"PRODUCT".equals(adjustmentKind)),
                "invalid balance adjustment identity");
        List<Long> rows =
                jdbc.sql(
                                """
                                INSERT INTO account_balance_adjustments (product_line, command_id, adjustment_kind, admin_user_id, admin_username, user_id, asset, amount_units, reference_id, reason)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (product_line, command_id) DO UPDATE SET command_id = EXCLUDED.command_id
                                WHERE account_balance_adjustments.adjustment_kind = EXCLUDED.adjustment_kind AND account_balance_adjustments.user_id = EXCLUDED.user_id
                                  AND account_balance_adjustments.asset = EXCLUDED.asset AND account_balance_adjustments.amount_units = EXCLUDED.amount_units
                                  AND account_balance_adjustments.reference_id = EXCLUDED.reference_id RETURNING adjustment_id\
                                """)
                        .params(
                                JdbcRows.enumName(product),
                                commandId,
                                adjustmentKind,
                                adminUserId,
                                Guards.isBlank(adminUsername) ? null : adminUsername.trim(),
                                userId,
                                asset,
                                amountUnits,
                                referenceId,
                                adminUserId == null ? null : reason)
                        .query(Long.class)
                        .list();
        if (rows.size() != 1)
            throw new AccountCommandRejectedException(
                    CoreResultCode.IDEMPOTENCY_CONFLICT.name(),
                    "conflicting balance adjustment reference");
    }

    public AdminCursorPage.CursorPage<AdminBalanceAdjustmentRecord> page(
            ProductLine product,
            Long adminUserId,
            Long userId,
            String adjustmentKind,
            AccountType accountType,
            String asset,
            String referenceId,
            AccountHistoryPageQuery pageQuery) {
        Guards.rejectIf(
                product == null
                        || (accountType != null
                                && accountType.productLine().orElse(null) != product),
                "adjustment account does not belong to product");
        int limit = pageQuery.limit();
        var sortSpec =
                new AdminCursorPage.SortSpec(
                        "createdAt", "created_at", "adjustment_id", pageQuery.descending());
        var cursor = pageQuery.after();
        List<Object> args = new ArrayList<>();
        args.add(product.name());
        args.add(adminUserId);
        args.add(adminUserId);
        args.add(userId);
        args.add(userId);
        args.add(adjustmentKind);
        args.add(adjustmentKind);
        args.add(accountType != null);
        args.add(asset);
        args.add(asset);
        args.add(referenceId);
        args.add(referenceId);
        AdminCursorPage.addCursorArgs(args, cursor);
        args.add(limit + 1);
        List<AdminBalanceAdjustmentRecord> rows =
                jdbc.sql(
                                """
                                SELECT adjustment_id, adjustment_kind, admin_user_id, admin_username, user_id, asset, amount_units, balance_after_units, reference_id, reason, created_at
                                  FROM account_balance_adjustments
                                 WHERE product_line = ? AND admin_user_id IS NOT NULL AND created_at IS NOT NULL
                                   AND (CAST(? AS text) IS NULL OR admin_user_id = ?) AND (CAST(? AS text) IS NULL OR user_id = ?)
                                   AND (CAST(? AS text) IS NULL OR adjustment_kind = ?) AND (? = false OR adjustment_kind = 'PRODUCT')
                                   AND (CAST(? AS text) IS NULL OR asset = ?) AND (CAST(? AS text) IS NULL OR reference_id = ?) %s
                                 ORDER BY %s %s, %s %s LIMIT ?\
                                """
                                        .formatted(
                                                AdminCursorPage.seekCondition(sortSpec, cursor),
                                                sortSpec.column(),
                                                sortSpec.directionSql(),
                                                sortSpec.idColumn(),
                                                sortSpec.directionSql()))
                        .params(JdbcRows.parameters(args.toArray()))
                        .query((rs, n) -> {
                            String kind = rs.getString("adjustment_kind");
                            return new AdminBalanceAdjustmentRecord(
                                    rs.getLong("adjustment_id"),
                                    kind,
                                    rs.getLong("admin_user_id"),
                                    rs.getString("admin_username"),
                                    rs.getLong("user_id"),
                                    "PRODUCT".equals(kind)
                                            ? AccountType.valueOf(product.accountTypeCode())
                                            : null,
                                    rs.getString("asset"),
                                    rs.getLong("amount_units"),
                                    rs.getBigDecimal("balance_after_units").longValueExact(),
                                    rs.getString("reference_id"),
                                    rs.getString("reason"),
                                    rs.getTimestamp("created_at").toInstant());
                        })
                        .list();
        return AdminCursorPage.page(
                rows,
                limit,
                sortSpec,
                AdminBalanceAdjustmentRecord::createdAt,
                AdminBalanceAdjustmentRecord::adjustmentId);
    }
}
