package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.FundIntent;
import com.surprising.gateway.c2c.model.C2cModels.C2cFundTotals;
import com.surprising.gateway.c2c.model.C2cProfileRows.Escrow;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 持久资金意图是重试时唯一的参数来源，不能根据广告或收款账号的新值重新组装。 */
@Repository
public class C2cFundsRepository {
    private static final String INTENT_SELECT = "SELECT *, intent_id AS id FROM c2c_fund_intents";

    public record Intent(
            UUID id,
            long transferId,
            String ownerType,
            UUID ownerId,
            String purpose,
            long sourceUserId,
            long targetUserId,
            String asset,
            long amountUnits,
            String status) {
        public boolean terminal() {
            return status.equals("APPLIED") || status.equals("REJECTED");
        }
    }

    private final JdbcClient jdbc;

    public C2cFundsRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<FundIntent> adminPage(String status, UUID ownerId, int count, int offset) {
        return jdbc.sql(
                        """
                        SELECT * FROM c2c_fund_intents WHERE (CAST(? AS text) IS NULL OR status=?)
                           AND (CAST(? AS uuid) IS NULL OR owner_id=?) ORDER BY updated_at DESC, intent_id DESC LIMIT ? OFFSET ?
                        """)
                .params(status, status, ownerId, ownerId, count, offset)
                .query(JdbcRows.mapperFor(FundIntent.class))
                .list();
    }

    public Intent createOrGet(
            String ownerType,
            UUID ownerId,
            String purpose,
            long sourceUserId,
            long targetUserId,
            String asset,
            long units) {
        if (ownerId == null
                || sourceUserId <= 0
                || targetUserId <= 0
                || sourceUserId == targetUserId
                || units <= 0
                || asset == null
                || !asset.matches("[A-Z0-9]{2,20}"))
            throw new IllegalArgumentException("C2C 资金意图无效");
        UUID id = UUID.randomUUID();
        jdbc.sql(
                        """
                        INSERT INTO c2c_fund_intents(intent_id, transfer_id, owner_type, owner_id, purpose, source_user_id, target_user_id, asset, amount_units)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(owner_type, owner_id, purpose) DO NOTHING
                        """)
                .params(
                        id,
                        transferId(id),
                        ownerType,
                        ownerId,
                        purpose,
                        sourceUserId,
                        targetUserId,
                        asset,
                        units)
                .update();
        var intent =
                jdbc.sql(INTENT_SELECT + " WHERE owner_type=? AND owner_id=? AND purpose=?")
                        .params(ownerType, ownerId, purpose)
                        .query(JdbcRows.mapperFor(Intent.class))
                        .single();
        Guards.rejectStateIf(
                intent.sourceUserId() != sourceUserId
                        || intent.targetUserId() != targetUserId
                        || !intent.asset().equals(asset)
                        || intent.amountUnits() != units,
                "C2C 原资金意图参数冲突，不能重新扣款或改收款人");
        return intent;
    }

    public Intent find(String ownerType, UUID ownerId, String purpose) {
        return jdbc.sql(INTENT_SELECT + " WHERE owner_type=? AND owner_id=? AND purpose=?")
                .params(ownerType, ownerId, purpose)
                .query(JdbcRows.mapperFor(Intent.class))
                .optional()
                .orElse(null);
    }

    public Intent get(UUID id) {
        return jdbc.sql(INTENT_SELECT + " WHERE intent_id=?")
                .params(id)
                .query(JdbcRows.mapperFor(Intent.class))
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("C2C 资金意图不存在"));
    }

    public List<Intent> due(int limit) {
        Guards.rejectIf(limit < 1 || limit > 64, "C2C 续办批量无效");
        return jdbc.sql(
                        INTENT_SELECT
                                + " WHERE status NOT IN ('APPLIED','REJECTED') AND"
                                + " retry_after<=now() ORDER BY retry_after, created_at LIMIT ?")
                .params(limit)
                .query(JdbcRows.mapperFor(Intent.class))
                .list();
    }

    public void advance(Intent intent, String next) {
        jdbc.sql(
                        "UPDATE c2c_fund_intents SET status=?, error_code=NULL, updated_at=now(),"
                                + " retry_after=now() WHERE intent_id=? AND status=?")
                .params(next, intent.id(), intent.status())
                .update();
    }

    public void reject(Intent intent, String code) {
        jdbc.sql(
                        "UPDATE c2c_fund_intents SET status='REJECTED', error_code=?,"
                                + " updated_at=now() WHERE intent_id=? AND status='PREPARED'")
                .params(safeCode(code, "SOURCE_DEBIT_REJECTED"), intent.id())
                .update();
    }

    public void retry(Intent intent, String code) {
        jdbc.sql(
                        "UPDATE c2c_fund_intents SET attempts=attempts+1, error_code=?,"
                                + " updated_at=now(), retry_after=now()+interval '3 seconds' WHERE"
                                + " intent_id=? AND status=?")
                .params(safeCode(code, "RESULT_UNKNOWN"), intent.id(), intent.status())
                .update();
    }

    /** 资金意图是托管统计根；只读已持久意图并按币种聚合，不创建SQL余额、不调用Core。 */
    public List<Escrow> escrowByOwner(long userId) {
        return jdbc.sql(
                        """
                        SELECT f.asset, a.scale_units AS asset_scale,
                            COALESCE(sum(CASE WHEN f.status='APPLIED' AND f.purpose IN ('AD_RESERVE','ORDER_RESERVE','MERCHANT_BOND') THEN f.amount_units::numeric
                                WHEN f.status='APPLIED' THEN -f.amount_units::numeric ELSE 0 END), 0) AS held,
                            count(*) FILTER(WHERE f.status NOT IN ('APPLIED','REJECTED')) AS pending,
                            count(*) FILTER(WHERE f.status='REJECTED' AND f.purpose NOT IN ('AD_RESERVE','ORDER_RESERVE','MERCHANT_BOND')) AS failed
                        FROM c2c_fund_intents f LEFT JOIN c2c_ads ad ON f.owner_type='AD' AND f.owner_id=ad.ad_id
                        LEFT JOIN c2c_orders o ON f.owner_type='ORDER' AND f.owner_id=o.order_id
                        LEFT JOIN c2c_merchant_bonds b ON f.owner_type='MERCHANT' AND f.owner_id=b.bond_id JOIN assets a ON a.asset=f.asset
                        WHERE COALESCE(ad.maker_user_id, o.seller_user_id, b.user_id)=? GROUP BY f.asset, a.scale_units
                        """)
                .params(userId)
                .query(JdbcRows.mapperFor(Escrow.class))
                .list();
    }

    public boolean hasPendingForUser(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_fund_intents WHERE"
                                    + " (source_user_id=? OR target_user_id=?) AND status NOT IN"
                                    + " ('APPLIED','REJECTED'))")
                        .params(userId, userId)
                        .query(Boolean.class)
                        .single());
    }

    public long pendingCount() {
        return jdbc.sql(
                        "SELECT count(*) FROM c2c_fund_intents WHERE status NOT IN"
                                + " ('APPLIED','REJECTED')")
                .query(Long.class)
                .single();
    }

    public long failedSettlementCount() {
        return jdbc.sql(
                        "SELECT count(*) FROM c2c_fund_intents WHERE status='REJECTED' AND purpose"
                                + " NOT IN ('AD_RESERVE','ORDER_RESERVE','MERCHANT_BOND')")
                .query(Long.class)
                .single();
    }

    public List<C2cFundTotals> confirmedTotals(long escrow, long fees) {
        return jdbc.sql(
                        """
                        SELECT asset,
                            COALESCE(sum(CASE WHEN target_user_id=? THEN amount_units::numeric WHEN source_user_id=? THEN -amount_units::numeric ELSE 0 END), 0) AS escrow,
                            COALESCE(sum(CASE WHEN target_user_id=? THEN amount_units::numeric WHEN source_user_id=? THEN -amount_units::numeric ELSE 0 END), 0) AS fees
                        FROM c2c_fund_intents WHERE status='APPLIED' GROUP BY asset
                        """)
                .params(escrow, escrow, fees, fees)
                .query(JdbcRows.mapperFor(C2cFundTotals.class))
                .list();
    }

    private static String safeCode(String code, String fallback) {
        return code != null && code.matches("[A-Z][A-Z0-9_]{0,79}") ? code : fallback;
    }

    private static long transferId(UUID id) {
        long value =
                ByteBuffer.wrap(Sha256Digests.bytes("c2c-funds:" + id)).getLong() & Long.MAX_VALUE;
        return value == 0 ? 1 : value;
    }
}
