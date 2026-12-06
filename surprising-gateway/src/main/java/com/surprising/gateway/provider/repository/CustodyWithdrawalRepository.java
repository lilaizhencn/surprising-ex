package com.surprising.gateway.provider.repository;

import com.surprising.gateway.provider.model.CustodyWithdrawalModels.*;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 只访问gateway_wallet_withdrawals；状态规则、动作审计和事件原子提交由StateService聚合。 */
@Repository
public class CustodyWithdrawalRepository {
    private static final String SELECT_COLS =
            "withdrawal_id, user_id, idempotency_key, request_sha256, chain, asset_symbol,"
                    + " custody_address_id, to_address, amount, amount_units, usdt_value,"
                    + " external_reference, spot_debit_reference, request_payload::text, status,"
                    + " wallet_response::text, wallet_withdrawal_id, error_code, error_message,"
                    + " created_at, updated_at, submitted_at, completed_at, admin_user_id,"
                    + " admin_username, admin_reason, fee_amount, fee_units, received_amount,"
                    + " received_units, network_id, network_revision, funding_source";
    private static final String REFUNDABLE_STATUSES =
            "'DEBITED', 'SUBMITTED', 'BROADCAST_UNKNOWN', 'FAILED_PENDING', 'REFUND_PENDING'";
    private static final String TERMINAL_SOURCE_STATUSES =
            "'DEBITED', 'SUBMITTED', 'BROADCAST_UNKNOWN', 'FAILED_PENDING'";
    private final JpaSqlOperations jdbcTemplate;

    public CustodyWithdrawalRepository(JpaSqlOperations jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public BigDecimal dailyTotal(long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(usdt_value), 0) FROM gateway_wallet_withdrawals WHERE user_id"
                        + " = ? AND created_at >= date_trunc('day', now()) AND status NOT IN"
                        + " ('REJECTED', 'REFUNDED')",
                BigDecimal.class,
                userId);
    }

    public void insertIntent(UUID id, CreateRequest request, String status, Instant now) {
        jdbcTemplate.update(
                """
                INSERT INTO gateway_wallet_withdrawals (
                    withdrawal_id, user_id, idempotency_key, request_sha256, chain, asset_symbol,
                    custody_address_id, to_address, amount, amount_units, usdt_value, external_reference,
                    spot_debit_reference, request_payload, status, created_at, updated_at,
                    fee_amount, fee_units, received_amount, received_units, network_id, network_revision, funding_source
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id,
                request.userId(),
                request.idempotencyKey(),
                request.requestHash(),
                request.chain(),
                request.assetSymbol(),
                request.custodyAddressId(),
                request.toAddress(),
                request.amount(),
                request.amountUnits(),
                request.usdtValue(),
                request.externalReference(),
                request.spotDebitReference(),
                request.requestPayload(),
                status,
                now,
                now,
                request.fees().fee(),
                request.fees().feeUnits(),
                request.fees().receivedAmount(),
                request.fees().receivedUnits(),
                request.fees().networkId(),
                request.fees().networkRevision(),
                request.fundingSource());
    }

    public WithdrawalRecord find(UUID withdrawalId) {
        return jdbcTemplate
                .queryOptional(selectSql("withdrawal_id = ?", 1), this::toRecord, withdrawalId)
                .orElse(null);
    }

    public WithdrawalRecord findByUserAndIdempotency(long userId, String idempotencyKey) {
        return jdbcTemplate
                .queryOptional(
                        selectSql("user_id = ? AND idempotency_key = ?", 1),
                        this::toRecord,
                        userId,
                        idempotencyKey)
                .orElse(null);
    }

    public int bindWalletId(UUID id, String walletWithdrawalId) {
        return jdbcTemplate.update(
                "UPDATE gateway_wallet_withdrawals SET wallet_withdrawal_id = ?, updated_at = now()"
                        + " WHERE withdrawal_id = ? AND wallet_withdrawal_id IS NULL",
                walletWithdrawalId,
                id);
    }

    public List<WithdrawalRecord> listForUser(long userId, String chain, String asset, int limit) {
        Guards.rejectIf(userId <= 0L, "userId must be positive");
        StringBuilder predicate = new StringBuilder("user_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (Guards.hasText(chain)) {
            predicate.append(" AND chain = ?");
            args.add(chain.trim());
        }
        if (Guards.hasText(asset)) {
            predicate.append(" AND asset_symbol = ?");
            args.add(asset.trim().toUpperCase());
        }
        return jdbcTemplate.query(
                selectSql(predicate.toString(), clamp(limit)), this::toRecord, args.toArray());
    }

    public List<WithdrawalRecord> list(String status, int limit) {
        int safeLimit = clamp(limit);
        return Guards.isBlank(status)
                ? jdbcTemplate.query(selectSql("TRUE", safeLimit), this::toRecord)
                : jdbcTemplate.query(
                        selectSql("status = ?", safeLimit),
                        this::toRecord,
                        status.trim().toUpperCase());
    }

    /**
     * Claim a bounded, fair recovery page; lease expiry only retries the original identities, never
     * authorizes refunds.
     */
    public List<WithdrawalRecord> claimRecoverable(
            Duration gracePeriod, Duration lease, int limit) {
        return jdbcTemplate.query(
                """
                WITH candidates AS (
                    SELECT withdrawal_id FROM gateway_wallet_withdrawals
                     WHERE status IN ('PROCESSING','DEBIT_UNKNOWN','DEBITED','BROADCAST_UNKNOWN','SUBMITTED','FAILED_PENDING','REFUND_PENDING')
                       AND updated_at <= now() - (? * interval '1 second') AND reconcile_after <= now()
                     ORDER BY reconcile_after, created_at, withdrawal_id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE gateway_wallet_withdrawals w SET reconcile_after = now() + (? * interval '1 second')
                 WHERE withdrawal_id IN (SELECT withdrawal_id FROM candidates) RETURNING w.*
                """,
                this::toRecord,
                Math.max(1, gracePeriod.getSeconds()),
                clamp(limit),
                Math.max(1, lease.getSeconds()));
    }

    public int recordAdminRetryRow(UUID id, long adminUserId, String adminUsername, String reason) {
        return updateByStatus(
                "admin_user_id = ?, admin_username = ?, admin_reason = ?",
                "'DEBIT_UNKNOWN', 'BROADCAST_UNKNOWN', 'REFUND_PENDING'",
                adminUserId,
                adminUsername,
                reason,
                id);
    }

    public int approveRow(UUID id, long adminUserId, String adminUsername, String reason) {
        return updateByStatus(
                "status = 'PROCESSING', admin_user_id = ?, admin_username = ?, admin_reason = ?",
                "'PENDING_APPROVAL'",
                adminUserId,
                adminUsername,
                reason,
                id);
    }

    public int rejectRow(UUID id, long adminUserId, String adminUsername, String reason) {
        return updateByStatus(
                "status = 'REJECTED', error_code = 'ADMIN_REJECTED', error_message = ?,"
                        + " admin_user_id = ?, admin_username = ?, admin_reason = ?",
                "'PENDING_APPROVAL'",
                reason,
                adminUserId,
                adminUsername,
                reason,
                id);
    }

    public int markDebitedRow(UUID id) {
        return updateByStatus(
                "status = 'DEBITED', error_code = NULL, error_message = NULL",
                "'PROCESSING', 'DEBIT_UNKNOWN', 'DEBITED'",
                id);
    }

    public int markDebitUnknownRow(UUID id, String error) {
        return updateByStatus(
                "status = 'DEBIT_UNKNOWN', error_code = 'SPOT_UNKNOWN', error_message = ?",
                "'PROCESSING', 'DEBIT_UNKNOWN'",
                error,
                id);
    }

    public int markSubmittedRow(UUID id, String walletResponse, String walletWithdrawalId) {
        return updateByStatus(
                "status = 'SUBMITTED', wallet_response = COALESCE(wallet_response, ?::jsonb),"
                    + " wallet_withdrawal_id = COALESCE(wallet_withdrawal_id, ?), submitted_at ="
                    + " COALESCE(submitted_at, now()), error_code = NULL, error_message = NULL",
                "'DEBITED', 'BROADCAST_UNKNOWN', 'SUBMITTED'",
                jsonOrEmpty(walletResponse),
                walletWithdrawalId,
                id);
    }

    public int markBroadcastUnknownRow(
            UUID id, String walletResponse, String error, String walletWithdrawalId) {
        return updateByStatus(
                "status = 'BROADCAST_UNKNOWN', wallet_response = ?::jsonb, wallet_withdrawal_id ="
                        + " COALESCE(wallet_withdrawal_id, ?), error_code = 'CUSTODY_UNKNOWN',"
                        + " error_message = ?",
                "'DEBITED', 'BROADCAST_UNKNOWN'",
                jsonOrEmpty(walletResponse),
                walletWithdrawalId,
                error,
                id);
    }

    public int markCompletedRow(UUID id, String walletResponse, String walletWithdrawalId) {
        return updateByStatus(
                "status = 'COMPLETED', wallet_response = ?::jsonb, wallet_withdrawal_id ="
                    + " COALESCE(wallet_withdrawal_id, ?), completed_at = now(), error_code = NULL,"
                    + " error_message = NULL",
                TERMINAL_SOURCE_STATUSES,
                jsonOrEmpty(walletResponse),
                walletWithdrawalId,
                id);
    }

    public int markFailurePendingRow(
            UUID id, String walletResponse, String error, String walletWithdrawalId) {
        return updateByStatus(
                "status = 'FAILED_PENDING', wallet_response = ?::jsonb, wallet_withdrawal_id ="
                    + " COALESCE(wallet_withdrawal_id, ?), error_code = 'CUSTODY_FAILURE_PENDING',"
                    + " error_message = ?",
                TERMINAL_SOURCE_STATUSES,
                jsonOrEmpty(walletResponse),
                walletWithdrawalId,
                error,
                id);
    }

    public int markRefundPendingRow(UUID id, String error, String walletResponse) {
        return updateByStatus(
                "status = 'REFUND_PENDING', wallet_response = COALESCE(?::jsonb, wallet_response),"
                        + " error_code = 'REFUND_UNKNOWN', error_message = ?",
                REFUNDABLE_STATUSES,
                walletResponse,
                error,
                id);
    }

    public int markRefundedRow(UUID id, String walletResponse, String reason) {
        return updateByStatus(
                "status = 'REFUNDED', wallet_response = ?::jsonb, error_code = 'REFUNDED',"
                        + " error_message = ?, completed_at = COALESCE(completed_at, now())",
                REFUNDABLE_STATUSES,
                jsonOrEmpty(walletResponse),
                reason,
                id);
    }

    public int markRejectedRow(UUID id, String code, String error) {
        return updateByStatus(
                "status = 'REJECTED', error_code = ?, error_message = ?",
                "'PENDING_APPROVAL', 'PROCESSING', 'DEBIT_UNKNOWN', 'REJECTED'",
                code,
                error,
                id);
    }

    public void lockForOutcome(UUID id) {
        jdbcTemplate.advisoryLock(id.toString());
    }

    public List<WithdrawalRecord> findByExternalReference(String externalReference) {
        return jdbcTemplate.query(
                selectSql("external_reference = ?", 2), this::toRecord, externalReference);
    }

    public List<WithdrawalRecord> findByWalletId(String walletWithdrawalId) {
        return jdbcTemplate.query(
                selectSql("wallet_withdrawal_id = ?", 2), this::toRecord, walletWithdrawalId);
    }

    /** 用户日额度锁；必须由Service事务持有到意图与事件一并提交。 */
    public void lockUserQuota(long userId) {
        jdbcTemplate.advisoryLock(userId);
    }

    private int updateByStatus(String setClause, String statusIn, Object... args) {
        return jdbcTemplate.update(
                "UPDATE gateway_wallet_withdrawals SET "
                        + setClause
                        + ", updated_at = now() WHERE withdrawal_id = ? AND status IN ("
                        + statusIn
                        + ")",
                args);
    }

    private static String selectSql(String predicate, int limit) {
        return "SELECT "
                + SELECT_COLS
                + " FROM gateway_wallet_withdrawals WHERE "
                + predicate
                + " ORDER BY created_at DESC LIMIT "
                + limit;
    }

    private static int clamp(int limit) {
        return Math.max(1, Math.min(limit, 200));
    }

    private static String jsonOrEmpty(String json) {
        return Objects.requireNonNullElse(json, "{}");
    }

    private WithdrawalRecord toRecord(ResultSet rs, int rowNum) throws SQLException {
        return new WithdrawalRecord(
                rs.getObject("withdrawal_id", UUID.class),
                rs.getLong("user_id"),
                rs.getString("idempotency_key"),
                rs.getString("request_sha256"),
                rs.getString("chain"),
                rs.getString("asset_symbol"),
                rs.getObject("custody_address_id", UUID.class),
                rs.getString("to_address"),
                rs.getString("amount"),
                rs.getLong("amount_units"),
                rs.getBigDecimal("usdt_value"),
                rs.getString("external_reference"),
                rs.getString("spot_debit_reference"),
                rs.getString("request_payload"),
                rs.getString("status"),
                rs.getString("wallet_response"),
                rs.getString("wallet_withdrawal_id"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                JpaSqlOperations.toInstant(rs, "created_at"),
                JpaSqlOperations.toInstant(rs, "updated_at"),
                JpaSqlOperations.toInstant(rs, "submitted_at"),
                JpaSqlOperations.toInstant(rs, "completed_at"),
                JpaSqlOperations.getNullableLong(rs, "admin_user_id"),
                rs.getString("admin_username"),
                rs.getString("admin_reason"),
                new FeeSnapshot(
                        rs.getString("fee_amount"),
                        rs.getLong("fee_units"),
                        rs.getString("received_amount"),
                        rs.getLong("received_units"),
                        rs.getInt("network_id"),
                        rs.getLong("network_revision")),
                rs.getString("funding_source"));
    }
}
