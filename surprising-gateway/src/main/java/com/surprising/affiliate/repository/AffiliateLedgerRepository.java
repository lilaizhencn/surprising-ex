package com.surprising.affiliate.repository;

import com.surprising.affiliate.config.AffiliateDatabase;
import com.surprising.affiliate.model.AffiliateModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.math.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AffiliateLedgerRepository {
    private static final RowMapper<SourceCursor> CURSOR_MAPPER =
            (r, n) -> new SourceCursor(r.getLong(1), r.getLong(2));
    private final JdbcClient jdbc;
    private final JdbcTemplate batches;

    public AffiliateLedgerRepository(AffiliateDatabase database) {
        this.jdbc = database.jdbc();
        this.batches = database.template();
    }

    public SourceCursor sourcePosition(String product) {
        return jdbc.sql(
                        "SELECT cluster_position,order_id FROM affiliate_source_progress WHERE"
                                + " product_line=?")
                .params(product)
                .query(CURSOR_MAPPER)
                .optional()
                .orElse(new SourceCursor(0, 0));
    }

    public void sourcePosition(String product, SourceCursor cursor, String error) {
        var read = readPosition(product);
        if (cursor.clusterPosition() > read.clusterPosition()
                || (cursor.clusterPosition() == read.clusterPosition()
                        && cursor.orderId() > read.orderId())) read = cursor;
        var pending =
                jdbc.sql(
                                "SELECT"
                                    + " cluster_position,order_id,previous_position,previous_order_id,user_id,error"
                                    + " FROM affiliate_deferred_fees WHERE product_line=? AND"
                                    + " resolved_at IS NULL ORDER BY cluster_position,order_id"
                                    + " LIMIT 1")
                        .params(product)
                        .query()
                        .listOfRows();
        var confirmed = read;
        if (!pending.isEmpty()) {
            var first = pending.getFirst();
            confirmed =
                    new SourceCursor(
                            ((Number) first.get("previous_position")).longValue(),
                            ((Number) first.get("previous_order_id")).longValue());
            String held =
                    "存在隔离待核算费用，确认游标保留；首笔日志 "
                            + first.get("cluster_position")
                            + "，订单 "
                            + first.get("order_id")
                            + "，来源 UID "
                            + first.get("user_id")
                            + "；"
                            + first.get("error")
                            + "；修复后后台按原身份重试";
            error = error == null ? held : error + "；" + held;
        }
        jdbc.sql(
                        """
                        INSERT INTO affiliate_source_progress(product_line,cluster_position,order_id,read_cluster_position,read_order_id,checked_at,error)
                        VALUES(?,?,?,?,?,clock_timestamp(),?) ON CONFLICT(product_line) DO UPDATE SET
                          cluster_position=EXCLUDED.cluster_position,order_id=EXCLUDED.order_id,read_cluster_position=EXCLUDED.read_cluster_position,
                          read_order_id=EXCLUDED.read_order_id,checked_at=EXCLUDED.checked_at,error=EXCLUDED.error\
                        """)
                .params(
                        product,
                        confirmed.clusterPosition(),
                        confirmed.orderId(),
                        read.clusterPosition(),
                        read.orderId(),
                        error)
                .update();
    }

    public SourceCursor readPosition(String product) {
        return jdbc.sql(
                        "SELECT read_cluster_position,read_order_id FROM affiliate_source_progress"
                                + " WHERE product_line=?")
                .params(product)
                .query(CURSOR_MAPPER)
                .optional()
                .orElse(new SourceCursor(0, 0));
    }

    public int deferredCount(String product, int limit) {
        return jdbc.sql(
                        "SELECT count(*) FROM (SELECT 1 FROM affiliate_deferred_fees WHERE"
                                + " product_line=? AND resolved_at IS NULL LIMIT ?) d")
                .params(product, limit)
                .query(Integer.class)
                .single();
    }

    public void deferFee(Fee fee, SourceCursor previous, String error, int retrySeconds) {
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_deferred_fees(product_line,cluster_position,order_id,user_id,asset,fee_units,occurred_at,previous_position,previous_order_id,error,next_attempt_at)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,clock_timestamp()+(?*interval '1"
                            + " second'))")
                .params(
                        fee.productLine(),
                        fee.clusterPosition(),
                        fee.orderId(),
                        fee.userId(),
                        fee.asset(),
                        fee.feeUnits(),
                        JdbcRows.timestamp(fee.occurredAt()),
                        previous.clusterPosition(),
                        previous.orderId(),
                        truncate(error),
                        retrySeconds)
                .update();
    }

    public List<Fee> deferredFees(String product, int limit) {
        return jdbc.sql(
                        """
                        SELECT d.*,f.user_id AS fact_user,f.asset AS fact_asset,f.fee_units AS fact_units,f.occurred_at AS fact_time
                        FROM affiliate_deferred_fees d JOIN trade_fee_facts f ON f.product_line=d.product_line AND f.order_id=d.order_id AND f.cluster_position=d.cluster_position
                        WHERE d.product_line=? AND d.resolved_at IS NULL AND d.next_attempt_at<=clock_timestamp()
                        ORDER BY d.next_attempt_at,d.cluster_position,d.order_id LIMIT ?\
                        """)
                .params(product, limit)
                .query((r, n) -> {
                    var fee =
                            new Fee(
                                    r.getLong("cluster_position"),
                                    r.getString("product_line"),
                                    r.getLong("user_id"),
                                    r.getLong("order_id"),
                                    r.getString("asset"),
                                    r.getLong("fee_units"),
                                    r.getTimestamp("occurred_at").toInstant());
                    Guards.rejectStateIf(
                            fee.userId() != r.getLong("fact_user")
                                    || !fee.asset().equals(r.getString("fact_asset"))
                                    || fee.feeUnits() != r.getLong("fact_units")
                                    || !fee.occurredAt()
                                            .equals(r.getTimestamp("fact_time").toInstant()),
                            "隔离费用与权威来源身份冲突，产品核算已暂停");
                    return fee;
                })
                .list();
    }

    public void retryDeferredFee(Fee fee, String error, int seconds) {
        jdbc.sql(
                        "UPDATE affiliate_deferred_fees SET"
                            + " attempt_count=attempt_count+1,last_attempt_at=clock_timestamp(),next_attempt_at=clock_timestamp()+(?*interval"
                            + " '1 second'),error=? WHERE product_line=? AND cluster_position=? AND"
                            + " order_id=? AND resolved_at IS NULL")
                .params(
                        seconds,
                        truncate(error),
                        fee.productLine(),
                        fee.clusterPosition(),
                        fee.orderId())
                .update();
    }

    public void resolveDeferredFee(Fee fee) {
        int changed =
                jdbc.sql(
                                """
                                UPDATE affiliate_deferred_fees d SET resolved_at=clock_timestamp(),receipt_id=f.receipt_id,error='已恢复核算',last_attempt_at=clock_timestamp()
                                FROM affiliate_fee_receipts f WHERE d.product_line=? AND d.cluster_position=? AND d.order_id=? AND d.resolved_at IS NULL
                                  AND f.product_line=d.product_line AND f.cluster_position=d.cluster_position AND f.order_id=d.order_id\
                                """)
                        .params(fee.productLine(), fee.clusterPosition(), fee.orderId())
                        .update();
        Guards.rejectStateIf(changed != 1, "隔离费用缺少唯一已提交核算凭证");
    }

    public void sourceError(String product, String error) {
        jdbc.sql(
                        "INSERT INTO affiliate_source_progress(product_line,checked_at,error)"
                            + " VALUES(?,clock_timestamp(),?) ON CONFLICT(product_line) DO UPDATE"
                            + " SET checked_at=EXCLUDED.checked_at,error=EXCLUDED.error")
                .params(product, error)
                .update();
    }

    public List<Map<String, Object>> sources() {
        return jdbc.sql(
                        """
                        SELECT p.product_line AS "productLine",p.cluster_position::text AS "clusterPosition",p.order_id::text AS "orderId",
                          p.read_cluster_position::text AS "readClusterPosition",p.read_order_id::text AS "readOrderId",
                          d.total::text AS "deferredCount",d.oldest AS "oldestDeferredAt",p.checked_at AS "checkedAt",p.error
                        FROM affiliate_source_progress p LEFT JOIN LATERAL(SELECT count(*) AS total,min(occurred_at) AS oldest FROM affiliate_deferred_fees WHERE product_line=p.product_line AND resolved_at IS NULL)d ON TRUE ORDER BY p.product_line\
                        """)
                .query()
                .listOfRows();
    }

    public boolean received(Fee fee) {
        var prior =
                jdbc.sql(
                                "SELECT source_user_id,order_id,asset,fee_units,occurred_at FROM"
                                        + " affiliate_fee_receipts WHERE product_line=? AND"
                                        + " cluster_position=? AND order_id=?")
                        .params(fee.productLine(), fee.clusterPosition(), fee.orderId())
                        .query()
                        .listOfRows();
        if (prior.isEmpty()) return false;
        var row = prior.getFirst();
        if (((Number) row.get("source_user_id")).longValue() != fee.userId()
                || ((Number) row.get("order_id")).longValue() != fee.orderId()
                || !row.get("asset").equals(fee.asset())
                || ((Number) row.get("fee_units")).longValue() != fee.feeUnits()
                || !((Timestamp) row.get("occurred_at")).toInstant().equals(fee.occurredAt()))
            throw new IllegalStateException("费用事实身份冲突");
        return true;
    }

    public long accruePool(Fee fee, long root, Settings settings, int rate) {
        var rows =
                jdbc.sql(
                                "SELECT fee_units,pool_units FROM affiliate_accrual_buckets WHERE"
                                        + " product_line=? AND order_id=? AND root_id=? AND"
                                        + " settings_version=? AND rate_ppm=? FOR UPDATE")
                        .params(fee.productLine(), fee.orderId(), root, settings.version(), rate)
                        .query()
                        .listOfRows();
        BigInteger priorFee =
                rows.isEmpty()
                        ? BigInteger.ZERO
                        : ((BigDecimal) rows.getFirst().get("fee_units")).toBigIntegerExact();
        BigInteger priorPool =
                rows.isEmpty()
                        ? BigInteger.ZERO
                        : ((BigDecimal) rows.getFirst().get("pool_units")).toBigIntegerExact();
        BigInteger total = priorFee.add(BigInteger.valueOf(fee.feeUnits()));
        BigInteger pool =
                total.multiply(BigInteger.valueOf(rate)).divide(BigInteger.valueOf(1_000_000));
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_accrual_buckets(product_line,order_id,root_id,settings_version,rate_ppm,fee_units,pool_units)"
                            + " VALUES(?,?,?,?,?,?,?) ON"
                            + " CONFLICT(product_line,order_id,root_id,settings_version,rate_ppm)"
                            + " DO UPDATE SET"
                            + " fee_units=EXCLUDED.fee_units,pool_units=EXCLUDED.pool_units")
                .params(
                        fee.productLine(),
                        fee.orderId(),
                        root,
                        settings.version(),
                        rate,
                        new BigDecimal(total),
                        new BigDecimal(pool))
                .update();
        return pool.subtract(priorPool).longValueExact();
    }

    public long receipt(
            Fee fee, Long inviter, Long root, Long settings, long pool, String disposition) {
        return jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_fee_receipts(product_line,cluster_position,source_user_id,order_id,asset,fee_units,occurred_at,inviter_id,root_id,settings_version,pool_units,disposition)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?) RETURNING receipt_id")
                .params(
                        fee.productLine(),
                        fee.clusterPosition(),
                        fee.userId(),
                        fee.orderId(),
                        fee.asset(),
                        fee.feeUnits(),
                        JdbcRows.timestamp(fee.occurredAt()),
                        inviter,
                        root,
                        settings,
                        pool,
                        disposition)
                .query(Long.class)
                .single();
    }

    public Map<Long, BigInteger> delegationBalances(Fee fee, List<TeamTerm> path) {
        if (path.isEmpty()) return Map.of();
        var args = new ArrayList<Object>(path.size() + 3);
        args.add(fee.productLine());
        args.add(fee.orderId());
        args.add(fee.asset());
        path.forEach(t -> args.add(t.termId()));
        var result = new HashMap<Long, BigInteger>();
        jdbc.sql(
                        "SELECT term_id,incoming_units FROM affiliate_delegation_buckets WHERE"
                                + " product_line=? AND order_id=? AND asset=? AND term_id IN ("
                                + String.join(",", Collections.nCopies(path.size(), "?"))
                                + ") FOR UPDATE")
                .params(JdbcRows.parameters(args.toArray()))
                .query(
                        (RowCallbackHandler)
                                r ->
                                        result.put(
                                                r.getLong(1),
                                                r.getBigDecimal(2).toBigIntegerExact()));
        return result;
    }

    public void allocations(
            long receipt,
            Fee fee,
            List<Allocation> rows,
            List<TeamTerm> path,
            Map<Long, BigInteger> prior) {
        batches.batchUpdate(
                "INSERT INTO"
                    + " affiliate_commissions(receipt_id,beneficiary_id,received_units,delegated_units,retained_units,term_id,share_ppm,product_line,asset,occurred_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                rows.stream()
                        .map(r ->
                                new Object[] {
                                    receipt,
                                    r.userId(),
                                    r.receivedUnits(),
                                    r.delegatedUnits(),
                                    r.retainedUnits(),
                                    r.termId(),
                                    r.sharePpm(),
                                    fee.productLine(),
                                    fee.asset(),
                                    JdbcRows.timestamp(fee.occurredAt())
                                })
                        .toList());
        if (!path.isEmpty()) {
            batches.batchUpdate(
                    "INSERT INTO"
                        + " affiliate_delegation_buckets(product_line,order_id,asset,term_id,incoming_units)"
                        + " VALUES(?,?,?,?,?) ON CONFLICT(product_line,order_id,asset,term_id) DO"
                        + " UPDATE SET incoming_units=EXCLUDED.incoming_units",
                    new BatchPreparedStatementSetter() {
                        public int getBatchSize() {
                            return path.size();
                        }

                        public void setValues(java.sql.PreparedStatement ps, int i)
                                throws java.sql.SQLException {
                            TeamTerm edge = path.get(i);
                            ps.setString(1, fee.productLine());
                            ps.setLong(2, fee.orderId());
                            ps.setString(3, fee.asset());
                            ps.setLong(4, edge.termId());
                            ps.setBigDecimal(
                                    5,
                                    new BigDecimal(
                                            prior.getOrDefault(edge.termId(), BigInteger.ZERO)
                                                    .add(
                                                            BigInteger.valueOf(
                                                                    rows.get(i).receivedUnits()))));
                        }
                    });
        }
        jdbc.sql(
                        """
                        INSERT INTO affiliate_settlement_groups(beneficiary_id,product_line,asset,first_fee_at,available_at)
                        SELECT c.beneficiary_id,c.product_line,c.asset,c.occurred_at,
                          CASE WHEN p.auto_settlement THEN GREATEST(CASE WHEN c.occurred_at<=p.settlement_cutoff_at THEN '-infinity'::timestamptz ELSE p.next_settlement_at END,c.occurred_at+(s.settlement_hours*interval '1 hour')) ELSE 'infinity' END
                        FROM affiliate_commissions c JOIN affiliate_profiles p ON p.user_id=c.beneficiary_id
                        CROSS JOIN LATERAL(SELECT settlement_hours FROM affiliate_settings ORDER BY version DESC LIMIT 1)s
                        WHERE c.receipt_id=? AND c.retained_units>0
                        ON CONFLICT(beneficiary_id,product_line,asset) DO UPDATE SET first_fee_at=LEAST(affiliate_settlement_groups.first_fee_at,EXCLUDED.first_fee_at),
                          available_at=CASE WHEN affiliate_settlement_groups.blocked THEN affiliate_settlement_groups.available_at ELSE LEAST(affiliate_settlement_groups.available_at,EXCLUDED.available_at) END\
                        """)
                .params(receipt)
                .update();
    }

    public List<Map<String, Object>> entries(long user, String product, long after, int limit) {
        return jdbc.sql(
                        """
                        SELECT c.commission_id::text AS "commissionId",f.product_line AS "productLine",f.asset,f.source_user_id::text AS "sourceUserId",
                          f.order_id::text AS "orderId",f.fee_units::text AS "feeUnits",c.received_units::text AS "receivedUnits",
                          c.delegated_units::text AS "delegatedUnits",c.retained_units::text AS "retainedUnits",f.occurred_at AS "occurredAt",
                          COALESCE(p.status,'UNSETTLED') AS status,p.payout_id::text AS "payoutId"
                        FROM affiliate_commissions c JOIN affiliate_fee_receipts f USING(receipt_id) LEFT JOIN affiliate_payouts p USING(payout_id)
                        WHERE c.beneficiary_id=? AND (?='' OR f.product_line=?) AND c.commission_id>? ORDER BY c.commission_id LIMIT ?\
                        """)
                .params(user, product, product, after, limit)
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> payoutGroups(boolean manual, int hours, int limit) {
        String order =
                (manual ? "g.checked_at NULLS FIRST" : "g.available_at")
                        + ",g.beneficiary_id,g.product_line,g.asset";
        return jdbc.sql(
                        """
                        SELECT g.beneficiary_id AS beneficiary,g.product_line AS product,g.asset,b.user_id AS budget,
                          recipient.status AS recipient_status,sender.status AS sender_status,
                          CASE WHEN ? OR p.next_settlement_at<=statement_timestamp() THEN statement_timestamp()-(?*interval '1 hour') ELSE p.settlement_cutoff_at END AS cutoff
                        FROM affiliate_settlement_groups g JOIN affiliate_profiles p ON p.user_id=g.beneficiary_id
                        LEFT JOIN affiliate_budget_accounts b ON b.product_line=g.product_line
                        LEFT JOIN gateway_users sender ON sender.user_id=b.user_id JOIN gateway_users recipient ON recipient.user_id=p.user_id
                        WHERE g.first_fee_at<=clock_timestamp()-(?*interval '1 hour')
                          AND (? OR (g.available_at<=clock_timestamp() AND p.auto_settlement AND (p.next_settlement_at<=clock_timestamp() OR g.first_fee_at<=p.settlement_cutoff_at)))
                        ORDER BY\
                        """
                                + " "
                                + order
                                + " LIMIT ? FOR UPDATE OF g SKIP LOCKED")
                .params(manual, hours, hours, manual, limit)
                .query()
                .listOfRows();
    }

    public int reserve(Map<String, Object> group, int limit) {
        long user = ((Number) group.get("beneficiary")).longValue();
        String product = group.get("product").toString(), asset = group.get("asset").toString();
        boolean sender =
                "NORMAL".equals(group.get("sender_status"))
                        || "TRADE_DISABLED".equals(group.get("sender_status"));
        if (group.get("budget") == null
                || !sender
                || !"NORMAL".equals(group.get("recipient_status"))
                || ((Number) group.get("budget")).longValue() == user) {
            jdbc.sql(
                            "UPDATE affiliate_settlement_groups SET"
                                + " checked_at=clock_timestamp(),available_at=clock_timestamp()+interval"
                                + " '1 minute',blocked=TRUE WHERE beneficiary_id=? AND"
                                + " product_line=? AND asset=?")
                    .params(user, product, asset)
                    .update();
            return 0;
        }
        var rows =
                jdbc.sql(
                                "SELECT commission_id,retained_units FROM affiliate_commissions"
                                    + " WHERE beneficiary_id=? AND product_line=? AND asset=? AND"
                                    + " payout_id IS NULL AND retained_units>0 AND occurred_at<=?"
                                    + " ORDER BY occurred_at,commission_id LIMIT ? FOR UPDATE")
                        .params(user, product, asset, group.get("cutoff"), limit)
                        .query()
                        .listOfRows();
        long total = 0;
        int count = 0;
        for (var row : rows) {
            long amount = ((Number) row.get("retained_units")).longValue();
            if (amount > Long.MAX_VALUE - total) break;
            total += amount;
            count++;
        }
        if (count > 0) {
            UUID id = UUID.randomUUID();
            jdbc.sql(
                            "INSERT INTO"
                                + " affiliate_payouts(payout_id,beneficiary_id,budget_user_id,product_line,asset,amount_units)"
                                + " VALUES(?,?,?,?,?,?)")
                    .params(id, user, group.get("budget"), product, asset, total)
                    .update();
            batches.batchUpdate(
                    "UPDATE affiliate_commissions SET payout_id=? WHERE commission_id=? AND"
                            + " payout_id IS NULL",
                    rows.subList(0, count).stream()
                            .map(r ->
                                    new Object[] {
                                        id, ((Number) r.get("commission_id")).longValue()
                                    })
                            .toList());
            Guards.rejectStateIf(
                    !payoutBalanced(
                            Map.of(
                                    "payout_id",
                                    id,
                                    "amount_units",
                                    total,
                                    "beneficiary_id",
                                    user,
                                    "product_line",
                                    product,
                                    "asset",
                                    asset)),
                    "结算单关联应付不守恒，准备事务已回滚");
        }
        var remaining =
                jdbc.sql(
                                "SELECT occurred_at FROM affiliate_commissions WHERE"
                                        + " beneficiary_id=? AND product_line=? AND asset=? AND"
                                        + " payout_id IS NULL AND retained_units>0 ORDER BY"
                                        + " occurred_at,commission_id LIMIT 1")
                        .params(user, product, asset)
                        .query(Timestamp.class)
                        .optional();
        if (remaining.isEmpty()) {
            jdbc.sql(
                            "DELETE FROM affiliate_settlement_groups WHERE beneficiary_id=? AND"
                                    + " product_line=? AND asset=?")
                    .params(user, product, asset)
                    .update();
        } else {
            jdbc.sql(
                            "UPDATE affiliate_settlement_groups SET"
                                + " first_fee_at=?,available_at=clock_timestamp(),blocked=FALSE,checked_at=clock_timestamp()"
                                + " WHERE beneficiary_id=? AND product_line=? AND asset=?")
                    .params(remaining.get(), user, product, asset)
                    .update();
        }
        return count;
    }

    public void deferAutomatic(Set<Long> users, int hours) {
        if (users.isEmpty()) return;
        String keys = String.join(",", Collections.nCopies(users.size(), "?"));
        var args = new ArrayList<Object>(users.size() + 3);
        args.add(hours);
        args.add(hours);
        args.add(hours);
        args.addAll(users);
        jdbc.sql(
                        """
                        UPDATE affiliate_profiles p SET
                          settlement_cutoff_at=CASE WHEN p.next_settlement_at<=statement_timestamp() THEN statement_timestamp()-(?*interval '1 hour') ELSE p.settlement_cutoff_at END,
                          next_settlement_at=CASE WHEN p.next_settlement_at>statement_timestamp() THEN p.next_settlement_at WHEN EXISTS(
                            SELECT 1 FROM affiliate_commissions c WHERE c.beneficiary_id=p.user_id AND c.payout_id IS NULL AND c.retained_units>0 AND c.occurred_at<=statement_timestamp()-(?*interval '1 hour'))
                            THEN statement_timestamp() ELSE statement_timestamp()+(?*interval '1 hour') END
                        WHERE p.auto_settlement AND p.user_id IN (\
                        """
                                + keys
                                + ")")
                .params(JdbcRows.parameters(args.toArray()))
                .update();
        var queueArgs = new ArrayList<Object>(users.size() + 1);
        queueArgs.add(hours);
        queueArgs.addAll(users);
        jdbc.sql(
                        """
                        UPDATE affiliate_settlement_groups g SET available_at=CASE WHEN p.auto_settlement
                          THEN GREATEST(CASE WHEN g.first_fee_at<=p.settlement_cutoff_at THEN '-infinity'::timestamptz ELSE p.next_settlement_at END,g.first_fee_at+(?*interval '1 hour')) ELSE 'infinity' END
                        FROM affiliate_profiles p WHERE p.user_id=g.beneficiary_id AND NOT g.blocked AND p.user_id IN (\
                        """
                                + keys
                                + ")")
                .params(JdbcRows.parameters(queueArgs.toArray()))
                .update();
    }

    public Optional<Map<String, Object>> claimPayout(UUID token, int seconds) {
        return jdbc
                .sql(
                        """
                        UPDATE affiliate_payouts SET claimed_until=clock_timestamp()+(?*interval '1 second'),claim_token=?,attempt_count=attempt_count+1,last_attempt_at=clock_timestamp()
                        WHERE payout_id=(SELECT payout_id FROM affiliate_payouts WHERE status IN('PENDING','UNKNOWN') AND next_attempt_at<=clock_timestamp()
                          AND (claimed_until IS NULL OR claimed_until<clock_timestamp()) ORDER BY next_attempt_at,last_attempt_at NULLS FIRST,created_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                        RETURNING *\
                        """)
                .params(seconds, token)
                .query()
                .listOfRows()
                .stream()
                .findFirst();
    }

    public boolean payoutBalanced(Map<String, Object> payout) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT COALESCE(sum(retained_units),0)=? AND count(*)>0 AND"
                                    + " bool_and(beneficiary_id=? AND product_line=? AND asset=?)"
                                    + " FROM affiliate_commissions WHERE payout_id=?")
                        .params(
                                payout.get("amount_units"),
                                payout.get("beneficiary_id"),
                                payout.get("product_line"),
                                payout.get("asset"),
                                payout.get("payout_id"))
                        .query(Boolean.class)
                        .single());
    }

    public void payoutResult(
            UUID id, UUID token, String status, String transfer, String error, int retrySeconds) {
        jdbc.sql(
                        "UPDATE affiliate_payouts SET"
                            + " status=?,transfer_id=COALESCE(?,transfer_id),error=?,claimed_until=NULL,next_attempt_at=clock_timestamp()+(?*interval"
                            + " '1 second'),paid_at=CASE WHEN ?='PAID' THEN clock_timestamp() ELSE"
                            + " NULL END WHERE payout_id=? AND claim_token=? AND status"
                            + " IN('PENDING','UNKNOWN')")
                .params(status, transfer, error, retrySeconds, status, id, token)
                .update();
    }

    public List<Map<String, Object>> payouts(Long user, long after, int limit) {
        return jdbc.sql(
                        """
                        SELECT payout_id::text AS "payoutId",beneficiary_id::text AS "userId",budget_user_id::text AS "budgetUserId",
                          product_line AS "productLine",asset,amount_units::text AS "amountUnits",status,transfer_id AS "transferId",error,
                          created_at AS "createdAt",paid_at AS "paidAt"
                        FROM affiliate_payouts WHERE (CAST(? AS bigint) IS NULL OR beneficiary_id=?) ORDER BY created_at DESC LIMIT ? OFFSET ?\
                        """)
                .params(user, user, limit, after)
                .query()
                .listOfRows();
    }

    public void retry(UUID id) {
        var rows =
                jdbc.sql("SELECT * FROM affiliate_payouts WHERE payout_id=? FOR UPDATE")
                        .params(id)
                        .query()
                        .listOfRows();
        Guards.rejectIf(rows.isEmpty(), "结算单不存在");
        var old = rows.getFirst();
        if ("PAID".equals(old.get("status")) || old.get("replacement_id") != null) return;
        if ("REJECTED".equals(old.get("status"))) {
            UUID replacement = UUID.randomUUID();
            jdbc.sql(
                            "INSERT INTO"
                                + " affiliate_payouts(payout_id,beneficiary_id,budget_user_id,product_line,asset,amount_units)"
                                + " VALUES(?,?,?,?,?,?)")
                    .params(
                            replacement,
                            old.get("beneficiary_id"),
                            old.get("budget_user_id"),
                            old.get("product_line"),
                            old.get("asset"),
                            old.get("amount_units"))
                    .update();
            jdbc.sql(
                            "UPDATE affiliate_payouts SET"
                                + " replacement_id=?,error=COALESCE(error,'')||? WHERE payout_id=?")
                    .params(replacement, "；已明确拒绝，替代结算单 " + replacement, id)
                    .update();
            jdbc.sql("UPDATE affiliate_commissions SET payout_id=? WHERE payout_id=?")
                    .params(replacement, id)
                    .update();
        }
    }

    private static String truncate(String error) {
        return error.substring(0, Math.min(500, error.length()));
    }
}
