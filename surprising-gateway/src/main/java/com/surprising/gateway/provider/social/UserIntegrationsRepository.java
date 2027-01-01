package com.surprising.gateway.provider.social;

import com.surprising.jdbc.JdbcRows;
import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 第三方深度生态集成仓储：Telegram 高危审批记录 + 社交增长任务核验。 */
@Repository
@Slf4j
public class UserIntegrationsRepository {
    private final JdbcClient jdbc;

    public UserIntegrationsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record TelegramApprovalRecord(
            String approvalId,
            long userId,
            String actionType,
            String summary,
            String status,
            Instant createdAt,
            Instant decidedAt,
            Instant expiresAt) {}

    public record SocialTaskRecord(
            long userId, String taskCode, String status, String rewardLabel, Instant completedAt) {}

    @PostConstruct
    public void ensureSchema() {
        try {
            jdbc.sql(
                            """
                            CREATE TABLE IF NOT EXISTS gateway_telegram_approvals (
                                approval_id VARCHAR(64) PRIMARY KEY,
                                user_id     BIGINT NOT NULL,
                                action_type VARCHAR(32) NOT NULL,
                                summary     VARCHAR(500) NOT NULL,
                                status      VARCHAR(24) NOT NULL DEFAULT 'PENDING',
                                created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                decided_at  TIMESTAMPTZ,
                                expires_at  TIMESTAMPTZ NOT NULL
                            )
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE INDEX IF NOT EXISTS ix_tg_approvals_user_created
                                ON gateway_telegram_approvals (user_id, created_at DESC)
                            """)
                    .update();
            jdbc.sql(
                            """
                            CREATE TABLE IF NOT EXISTS gateway_user_social_tasks (
                                user_id      BIGINT NOT NULL,
                                task_code    VARCHAR(48) NOT NULL,
                                status       VARCHAR(24) NOT NULL DEFAULT 'COMPLETED',
                                reward_label VARCHAR(128) NOT NULL,
                                completed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                                PRIMARY KEY (user_id, task_code)
                            )
                            """)
                    .update();
        } catch (Exception ex) {
            log.warn("UserIntegrationsRepository.ensureSchema skipped: {}", ex.getMessage());
        }
    }

    @Transactional
    public TelegramApprovalRecord createApproval(
            long userId, String actionType, String summary, Instant now, Instant expiresAt) {
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.sql(
                        """
                        INSERT INTO gateway_telegram_approvals (
                            approval_id, user_id, action_type, summary, status, created_at, expires_at
                        ) VALUES (:id, :userId, :actionType, :summary, 'PENDING', :now, :expiresAt)
                        """)
                .param("id", id)
                .param("userId", userId)
                .param("actionType", actionType)
                .param("summary", summary)
                .param("now", JdbcRows.timestamp(now))
                .param("expiresAt", JdbcRows.timestamp(expiresAt))
                .update();
        return new TelegramApprovalRecord(
                id, userId, actionType, summary, "PENDING", now, null, expiresAt);
    }

    public Optional<TelegramApprovalRecord> findApproval(String approvalId) {
        return jdbc.sql(
                        """
                        SELECT approval_id, user_id, action_type, summary, status,
                               created_at, decided_at, expires_at
                        FROM gateway_telegram_approvals
                        WHERE approval_id = ?
                        """)
                .param(approvalId)
                .query(JdbcRows.mapperFor(TelegramApprovalRecord.class))
                .optional();
    }

    public List<TelegramApprovalRecord> recentApprovals(long userId, int limit) {
        return jdbc.sql(
                        """
                        SELECT approval_id, user_id, action_type, summary, status,
                               created_at, decided_at, expires_at
                        FROM gateway_telegram_approvals
                        WHERE user_id = ?
                        ORDER BY created_at DESC
                        LIMIT ?
                        """)
                .param(userId)
                .param(limit)
                .query(JdbcRows.mapperFor(TelegramApprovalRecord.class))
                .list();
    }

    @Transactional
    public Optional<TelegramApprovalRecord> decideApproval(
            String approvalId, long userId, boolean approve, Instant now) {
        String nextStatus = approve ? "APPROVED" : "REJECTED";
        int updated =
                jdbc.sql(
                                """
                                UPDATE gateway_telegram_approvals
                                SET status = :status, decided_at = :now
                                WHERE approval_id = :id AND user_id = :userId
                                  AND status = 'PENDING' AND expires_at > :now
                                """)
                        .param("status", nextStatus)
                        .param("now", JdbcRows.timestamp(now))
                        .param("id", approvalId)
                        .param("userId", userId)
                        .update();
        if (updated == 0) {
            return Optional.empty();
        }
        return findApproval(approvalId);
    }

    public List<SocialTaskRecord> completedTasks(long userId) {
        return jdbc.sql(
                        """
                        SELECT user_id, task_code, status, reward_label, completed_at
                        FROM gateway_user_social_tasks
                        WHERE user_id = ?
                        ORDER BY completed_at DESC
                        """)
                .param(userId)
                .query(JdbcRows.mapperFor(SocialTaskRecord.class))
                .list();
    }

    @Transactional
    public void completeTask(long userId, String taskCode, String rewardLabel, Instant now) {
        jdbc.sql(
                        """
                        INSERT INTO gateway_user_social_tasks (
                            user_id, task_code, status, reward_label, completed_at
                        ) VALUES (:userId, :taskCode, 'COMPLETED', :rewardLabel, :now)
                        ON CONFLICT (user_id, task_code) DO NOTHING
                        """)
                .param("userId", userId)
                .param("taskCode", taskCode)
                .param("rewardLabel", rewardLabel)
                .param("now", JdbcRows.timestamp(now))
                .update();
    }

    /** 导出最近 N 天资金账本记录用于税务/对账 CSV（兼容字段缺失，永不报错）。 */
    public List<LedgerCsvRow> exportLedgerRows(long userId, int days) {
        try {
            return jdbc.sql(
                            """
                            SELECT created_at, asset, amount_units, balance_after_units,
                                   COALESCE(reference_type, 'LEDGER') AS reference_type,
                                   COALESCE(reference_id, '') AS reference_id
                            FROM account_ledger_entries
                            WHERE user_id = :userId
                              AND created_at >= NOW() - (:days || ' days')::INTERVAL
                            ORDER BY created_at DESC
                            LIMIT 2000
                            """)
                    .param("userId", userId)
                    .param("days", Math.max(1, Math.min(days, 365)))
                    .query(JdbcRows.mapperFor(LedgerCsvRow.class))
                    .list();
        } catch (Exception ex) {
            log.debug("exportLedgerRows fallback empty: {}", ex.getMessage());
            return List.of();
        }
    }

    /** 查询用户专属邀请码（用于 X 一键晒单与邀请分享）。 */
    public Optional<String> findAffiliateInviteCode(long userId) {
        try {
            return jdbc.sql(
                            """
                            SELECT invite_code FROM gateway_affiliate_profiles
                            WHERE user_id = ? LIMIT 1
                            """)
                    .param(userId)
                    .query(String.class)
                    .optional();
        } catch (Exception ignored) {
            return Optional.empty();
        }
    }

    /** 查询即将到期的交割/期权合约（用于生成 Google 日历提醒）。 */
    public List<UpcomingExpiryRow> upcomingExpiries(int limit) {
        try {
            return jdbc.sql(
                            """
                            SELECT symbol, contract_type, expiry_time
                            FROM instruments
                            WHERE expiry_time IS NOT NULL AND expiry_time > NOW()
                              AND status = 'TRADING'
                            ORDER BY expiry_time ASC
                            LIMIT ?
                            """)
                    .param(Math.max(1, Math.min(limit, 20)))
                    .query(JdbcRows.mapperFor(UpcomingExpiryRow.class))
                    .list();
        } catch (Exception ignored) {
            return List.of();
        }
    }

    public record LedgerCsvRow(
            Instant createdAt,
            String asset,
            String amountUnits,
            String balanceAfterUnits,
            String referenceType,
            String referenceId) {}

    public record UpcomingExpiryRow(String symbol, String contractType, Instant expiryTime) {}
}
