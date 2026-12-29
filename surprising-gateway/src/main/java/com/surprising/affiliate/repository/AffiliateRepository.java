package com.surprising.affiliate.repository;

import com.surprising.affiliate.config.AffiliateDatabase;
import com.surprising.affiliate.model.AffiliateModels.*;
import com.surprising.affiliate.model.AffiliateRelationshipException;
import com.surprising.jdbc.JdbcRows;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Affiliate aggregate persistence; no trading balance writes or online Core reads. */
@Repository
public class AffiliateRepository {
    private static final String AVAILABLE_AT_EXPR =
            "GREATEST(CASE WHEN g.first_fee_at<=p.settlement_cutoff_at THEN"
                    + " '-infinity'::timestamptz ELSE p.next_settlement_at"
                    + " END,g.first_fee_at+(%s*interval '1 hour'))";
    private static final String LATEST_HOURS_JOIN =
            "FROM affiliate_profiles p CROSS JOIN LATERAL(SELECT settlement_hours FROM"
                    + " affiliate_settings ORDER BY version DESC LIMIT 1)s WHERE"
                    + " p.user_id=g.beneficiary_id";
    private static final RowMapper<Invitation> INVITATION_MAPPER =
            (r, n) ->
                    new Invitation(
                            r.getString("token"),
                            r.getString("inviter_id"),
                            r.getString("target_id"),
                            true,
                            r.getInt("share_ppm"),
                            r.getTimestamp("expires_at").toInstant(),
                            r.getString("accepted_by"));
    private final JdbcClient jdbc;

    public AffiliateRepository(AffiliateDatabase database) {
        this.jdbc = database.jdbc();
    }

    public void lock() {
        jdbc.sql("SELECT pg_advisory_xact_lock(714280031)").query().listOfRows();
    }

    public Instant now() {
        return jdbc.sql("SELECT clock_timestamp()")
                .query(JdbcRows.mapperFor(Instant.class))
                .single();
    }

    public void ensureProfile(long userId, String code) {
        jdbc.sql(
                        "INSERT INTO affiliate_profiles(user_id,invite_code,next_settlement_at)"
                            + " SELECT user_id,?,clock_timestamp()+((SELECT settlement_hours FROM"
                            + " affiliate_settings ORDER BY version DESC LIMIT 1)*interval '1"
                            + " hour') FROM gateway_users WHERE user_id=? ON CONFLICT(user_id) DO"
                            + " NOTHING")
                .params(code, userId)
                .update();
    }

    public void shortenInviteCodeIfLong(long userId, String shortCode) {
        jdbc.sql(
                        "UPDATE affiliate_profiles SET invite_code=? WHERE user_id=? AND"
                                + " length(invite_code) > 12")
                .params(shortCode, userId)
                .update();
    }

    public Profile profile(long userId) {
        return findProfile(userId).orElseThrow(() -> new IllegalArgumentException("用户不存在"));
    }

    public Optional<Profile> findProfile(long userId) {
        return jdbc.sql("SELECT * FROM affiliate_profiles WHERE user_id=?")
                .params(userId)
                .query(JdbcRows.mapperFor(Profile.class))
                .optional();
    }

    public Optional<Long> codeOwner(String code) {
        return jdbc.sql("SELECT user_id FROM affiliate_profiles WHERE invite_code=?")
                .params(code)
                .query(Long.class)
                .optional();
    }

    public Settings settings(Instant at) {
        return jdbc.sql(
                        "SELECT * FROM affiliate_settings WHERE effective_at<=? ORDER BY version"
                                + " DESC LIMIT 1")
                .params(JdbcRows.timestamp(at))
                .query(JdbcRows.mapperFor(Settings.class))
                .optional()
                .orElseThrow(() -> new IllegalStateException("返佣配置尚未生效"));
    }

    public void settings(SettingsInput input, long actor) {
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_settings(referral_rate_ppm,kol_rate_ppm,settlement_hours,actor_id,reason)"
                            + " VALUES(?,?,?,?,?)")
                .params(
                        input.referralRatePpm(),
                        input.kolRatePpm(),
                        input.settlementHours(),
                        actor,
                        input.reason())
                .update();
        jdbc.sql(
                        "UPDATE affiliate_profiles SET"
                            + " next_settlement_at=LEAST(next_settlement_at,clock_timestamp()+(? *"
                            + " interval '1 hour'))")
                .params(input.settlementHours())
                .update();
        jdbc.sql(
                        "UPDATE affiliate_settlement_groups g SET available_at=CASE WHEN"
                                + " p.auto_settlement THEN "
                                + AVAILABLE_AT_EXPR.formatted("?")
                                + " ELSE 'infinity' END,blocked=FALSE FROM affiliate_profiles p"
                                + " WHERE p.user_id=g.beneficiary_id")
                .params(input.settlementHours())
                .update();
    }

    public void configure(long userId, ProfileInput input, long actor) {
        jdbc.sql(
                        "UPDATE affiliate_profiles SET kol_suspended=CASE WHEN ? THEN FALSE WHEN"
                                + " kol_enabled THEN TRUE ELSE kol_suspended"
                                + " END,kol_enabled=?,auto_settlement=?,rate_ppm=? WHERE user_id=?")
                .params(
                        input.kolEnabled(),
                        input.kolEnabled(),
                        input.autoSettlement(),
                        input.ratePpm(),
                        userId)
                .update();
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_profile_history(user_id,kol_enabled,auto_settlement,rate_ppm,actor_id,reason)"
                            + " VALUES(?,?,?,?,?,?)")
                .params(
                        userId,
                        input.kolEnabled(),
                        input.autoSettlement(),
                        input.ratePpm(),
                        actor,
                        input.reason())
                .update();
        jdbc.sql(
                        "UPDATE affiliate_settlement_groups g SET available_at=CASE WHEN ? THEN "
                                + AVAILABLE_AT_EXPR.formatted("s.settlement_hours")
                                + " ELSE 'infinity' END,blocked=FALSE "
                                + LATEST_HOURS_JOIN
                                + " AND p.user_id=?")
                .params(input.autoSettlement(), userId)
                .update();
        audit(actor, "PROFILE", userId, input.reason());
    }

    public boolean suspended(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT kol_suspended FROM affiliate_profiles WHERE user_id=?")
                        .params(userId)
                        .query(Boolean.class)
                        .single());
    }

    public Optional<Long> inviter(long userId, Instant at) {
        return jdbc.sql(
                        "SELECT inviter_id FROM affiliate_referrals WHERE user_id=? AND"
                                + " accepted_at<=?")
                .params(userId, JdbcRows.timestamp(at))
                .query(Long.class)
                .optional();
    }

    public void bind(long user, long inviter) {
        jdbc.sql("INSERT INTO affiliate_referrals(user_id,inviter_id) VALUES(?,?)")
                .params(user, inviter)
                .update();
        audit(user, "ACCEPT_REFERRAL", inviter, "接受邀请");
    }

    public boolean descendant(long ancestor, long user) {
        if (ancestor == user) return true;
        return Boolean.TRUE.equals(
                jdbc.sql(
                                """
                                WITH RECURSIVE ancestors(id) AS (
                                  SELECT inviter_id FROM affiliate_referrals WHERE user_id=?
                                  UNION SELECT r.inviter_id FROM affiliate_referrals r JOIN ancestors a ON r.user_id=a.id
                                ) SELECT EXISTS(SELECT 1 FROM ancestors WHERE id=?)\
                                """)
                        .params(user, ancestor)
                        .query(Boolean.class)
                        .single());
    }

    public Optional<TeamTerm> parent(long user, Instant at) {
        return jdbc.sql(
                        "SELECT term_id,parent_id,child_id,share_ppm FROM affiliate_team_terms"
                            + " WHERE child_id=? AND effective_from<=? AND (effective_until IS NULL"
                            + " OR effective_until>?) ORDER BY effective_from DESC,term_id DESC"
                            + " LIMIT 1")
                .params(user, JdbcRows.timestamp(at), JdbcRows.timestamp(at))
                .query(JdbcRows.mapperFor(TeamTerm.class))
                .optional();
    }

    public List<PathNode> lineage(long user, Instant at, int limit) {
        return jdbc.sql(
                        """
                        WITH RECURSIVE path(user_id,term_id,parent_id,share_ppm) AS (
                          SELECT u.id,t.term_id,t.parent_id,t.share_ppm FROM (VALUES(CAST(? AS bigint))) u(id)
                          LEFT JOIN affiliate_team_terms t ON t.child_id=u.id AND t.effective_from<=? AND (t.effective_until IS NULL OR t.effective_until>?)
                          UNION
                          SELECT p.parent_id,t.term_id,t.parent_id,t.share_ppm FROM path p
                          LEFT JOIN affiliate_team_terms t ON t.child_id=p.parent_id AND t.effective_from<=? AND (t.effective_until IS NULL OR t.effective_until>?) WHERE p.parent_id IS NOT NULL
                        ) SELECT p.*,u.user_id IS NOT NULL AS present,COALESCE(h.kol_enabled,FALSE) AS enabled,h.rate_ppm
                        FROM path p LEFT JOIN affiliate_profiles u ON u.user_id=p.user_id AND u.created_at<=?
                        LEFT JOIN LATERAL(SELECT kol_enabled,rate_ppm FROM affiliate_profile_history WHERE user_id=p.user_id AND effective_at<=? ORDER BY effective_at DESC,version DESC LIMIT 1) h ON TRUE LIMIT ?\
                        """)
                .params(
                        user,
                        JdbcRows.timestamp(at),
                        JdbcRows.timestamp(at),
                        JdbcRows.timestamp(at),
                        JdbcRows.timestamp(at),
                        JdbcRows.timestamp(at),
                        JdbcRows.timestamp(at),
                        limit)
                .query((r, n) -> {
                    if (!r.getBoolean("present"))
                        throw new AffiliateRelationshipException("团队历史资料不完整，核算已暂停");
                    long id = r.getLong("user_id");
                    Long term = JdbcRows.getNullableLong(r, "term_id");
                    return new PathNode(
                            new Node(
                                    id,
                                    r.getBoolean("enabled"),
                                    JdbcRows.getNullableInt(r, "rate_ppm")),
                            term == null
                                    ? null
                                    : new TeamTerm(
                                            term,
                                            r.getLong("parent_id"),
                                            id,
                                            r.getInt("share_ppm")));
                })
                .list();
    }

    /** Writers use the exclusive configuration lock; independent products may read concurrently. */
    public void readLock() {
        jdbc.sql("SELECT pg_advisory_xact_lock_shared(714280031)").query().listOfRows();
    }

    public boolean tryReadLock() {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT pg_try_advisory_xact_lock_shared(714280031)")
                        .query(Boolean.class)
                        .single());
    }

    public boolean tryProductLock(String product) {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT pg_try_advisory_xact_lock(714280032,?)")
                        .params(ProductLine.valueOf(product).name().hashCode())
                        .query(Boolean.class)
                        .single());
    }

    public boolean trySettlementLock() {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT pg_try_advisory_xact_lock(714280033)")
                        .query(Boolean.class)
                        .single());
    }

    public void productLock(String product) {
        jdbc.sql("SELECT pg_advisory_xact_lock(714280032,?)")
                .params(ProductLine.valueOf(product).name().hashCode())
                .query()
                .listOfRows();
    }

    public void term(long parent, long child, int share, long actor) {
        Instant at = now();
        jdbc.sql(
                        "UPDATE affiliate_team_terms SET effective_until=? WHERE child_id=? AND"
                                + " effective_until IS NULL")
                .params(JdbcRows.timestamp(at), child)
                .update();
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_team_terms(parent_id,child_id,share_ppm,effective_from,actor_id)"
                            + " VALUES(?,?,?,?,?)")
                .params(parent, child, share, JdbcRows.timestamp(at), actor)
                .update();
        audit(actor, "TEAM_SHARE", child, "sharePpm=" + share);
    }

    public Invitation invitation(String code) {
        return jdbc.sql("SELECT * FROM affiliate_invitations WHERE token=?")
                .params(code)
                .query(INVITATION_MAPPER)
                .optional()
                .orElseThrow(() -> new IllegalArgumentException("邀请码不存在或已失效"));
    }

    public void createInvitation(String code, long inviter, Long target, int share) {
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_invitations(token,inviter_id,target_id,share_ppm,expires_at)"
                            + " VALUES(?,?,?,?,clock_timestamp()+interval '7 days')")
                .params(code, inviter, target, share)
                .update();
    }

    public void acceptInvitation(String code, long user) {
        jdbc.sql(
                        "UPDATE affiliate_invitations SET"
                                + " accepted_by=?,accepted_at=clock_timestamp() WHERE token=? AND"
                                + " accepted_by IS NULL")
                .params(user, code)
                .update();
    }

    public List<Invitation> invitations(long user) {
        return jdbc.sql(
                        "SELECT * FROM affiliate_invitations WHERE (target_id=? OR inviter_id=?)"
                            + " AND accepted_by IS NULL AND expires_at>clock_timestamp() ORDER BY"
                            + " created_at DESC LIMIT 100")
                .params(user, user)
                .query(INVITATION_MAPPER)
                .list();
    }

    public List<Map<String, Object>> members(long parent, long after, int limit) {
        return jdbc.sql(
                        """
                        SELECT p.user_id::text AS "userId",p.kol_enabled AS "kolEnabled",r.accepted_at AS "acceptedAt",
                          t.share_ppm AS "sharePpm",t.parent_id::text AS "teamParentId",
                          (SELECT count(*)::text FROM affiliate_referrals c WHERE c.inviter_id=p.user_id) AS "directInviteCount"
                        FROM affiliate_referrals r JOIN affiliate_profiles p ON p.user_id=r.user_id
                        LEFT JOIN affiliate_team_terms t ON t.child_id=p.user_id AND t.effective_until IS NULL
                        WHERE r.inviter_id=? AND p.user_id>? ORDER BY p.user_id LIMIT ?\
                        """)
                .params(parent, after, limit)
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> memberContacts(List<Long> members) {
        if (members.isEmpty()) return List.of();
        String placeholders = String.join(",", Collections.nCopies(members.size(), "?"));
        return jdbc.sql(
                        """
                        SELECT u.user_id::text AS "userId", u.username AS "username",
                          u.email AS "email", u.phone AS "phone",
                          (SELECT tg.subject FROM gateway_telegram_identities tg
                           WHERE tg.user_id = u.user_id AND tg.revoked_at IS NULL
                           ORDER BY tg.created_at DESC LIMIT 1) AS "telegram"
                        FROM gateway_users u
                        WHERE u.user_id IN (\
                        """
                                + placeholders
                                + ")")
                .params(JdbcRows.parameters(members.toArray()))
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> memberContributions(long parent, List<Long> members) {
        if (members.isEmpty()) return List.of();
        var args = new ArrayList<Object>(members.size() + 3);
        args.add(parent);
        args.addAll(members);
        args.add(parent);
        args.add(parent);
        return jdbc.sql(
                        """
                        WITH selected AS (SELECT user_id FROM affiliate_referrals WHERE inviter_id=? AND user_id IN (\
                        """
                                + String.join(",", Collections.nCopies(members.size(), "?"))
                                + """
                                )), contributed AS (
                                  SELECT s.user_id AS branch,f.receipt_id FROM selected s JOIN affiliate_fee_receipts f ON f.source_user_id=s.user_id WHERE f.inviter_id=?
                                  UNION SELECT s.user_id,c.receipt_id FROM selected s JOIN affiliate_commissions c ON c.beneficiary_id=s.user_id
                                ) SELECT b.branch::text AS "userId",f.product_line AS "productLine",f.asset,
                                  sum(f.fee_units)::text AS "feeUnits",sum(c.received_units)::text AS "receivedUnits",sum(c.retained_units)::text AS "retainedUnits"
                                FROM contributed b JOIN affiliate_fee_receipts f USING(receipt_id) JOIN affiliate_commissions c ON c.receipt_id=f.receipt_id AND c.beneficiary_id=?
                                GROUP BY b.branch,f.product_line,f.asset ORDER BY b.branch,f.product_line,f.asset\
                                """)
                .params(JdbcRows.parameters(args.toArray()))
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> summary(long user, String product) {
        return jdbc.sql(
                        """
                        SELECT f.product_line AS "productLine",f.asset,sum(c.received_units)::text AS "receivedUnits",sum(c.delegated_units)::text AS "delegatedUnits",
                          sum(c.retained_units)::text AS "retainedUnits",COALESCE(sum(c.retained_units) FILTER(WHERE c.payout_id IS NULL),0)::text AS "pendingUnits",
                          COALESCE(sum(c.retained_units) FILTER(WHERE p.status='PAID'),0)::text AS "paidUnits",
                          COALESCE(sum(c.retained_units) FILTER(WHERE c.payout_id IS NOT NULL AND p.status<>'PAID'),0)::text AS "inFlightUnits",
                          sum(f.fee_units)::text AS "teamFeeUnits",count(DISTINCT f.source_user_id)::text AS "tradingUsers",
                          COALESCE(sum(f.fee_units) FILTER(WHERE f.inviter_id=?),0)::text AS "directFeeUnits"
                        FROM affiliate_commissions c JOIN affiliate_fee_receipts f USING(receipt_id) LEFT JOIN affiliate_payouts p USING(payout_id)
                        WHERE c.beneficiary_id=? AND (?='' OR f.product_line=?) GROUP BY f.product_line,f.asset ORDER BY f.product_line,f.asset\
                        """)
                .params(user, user, product, product)
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> counts(long user) {
        return jdbc.sql(
                        """
                        WITH RECURSIVE team(id) AS (
                          SELECT user_id FROM affiliate_referrals WHERE inviter_id=?
                          UNION SELECT r.user_id FROM team t CROSS JOIN LATERAL(SELECT user_id FROM affiliate_referrals WHERE inviter_id=t.id OFFSET 0) r
                        ) SELECT (SELECT count(*) FROM affiliate_referrals WHERE inviter_id=?)::text AS "directInviteCount",(SELECT count(*) FROM team)::text AS "teamInviteCount\"\
                        """)
                .params(user, user)
                .query()
                .listOfRows();
    }

    public List<Map<String, Object>> profiles(long after, int limit) {
        return jdbc.sql(
                        "SELECT user_id::text AS \"userId\",invite_code AS"
                            + " \"inviteCode\",kol_enabled AS \"kolEnabled\",auto_settlement AS"
                            + " \"autoSettlement\",rate_ppm AS \"ratePpm\" FROM affiliate_profiles"
                            + " WHERE user_id>? ORDER BY user_id LIMIT ?")
                .params(after, limit)
                .query()
                .listOfRows();
    }

    public void budget(String product, long user, long actor, String reason) {
        jdbc.sql(
                        "INSERT INTO"
                            + " affiliate_budget_accounts(product_line,user_id,actor_id,reason)"
                            + " VALUES(?,?,?,?) ON CONFLICT(product_line) DO UPDATE SET"
                            + " user_id=EXCLUDED.user_id,actor_id=EXCLUDED.actor_id,reason=EXCLUDED.reason,updated_at=clock_timestamp()")
                .params(product, user, actor, reason)
                .update();
        jdbc.sql(
                        "UPDATE affiliate_settlement_groups g SET available_at=CASE WHEN"
                                + " p.auto_settlement THEN "
                                + AVAILABLE_AT_EXPR.formatted("s.settlement_hours")
                                + " ELSE 'infinity' END,blocked=FALSE "
                                + LATEST_HOURS_JOIN
                                + " AND g.product_line=?")
                .params(product)
                .update();
        audit(actor, "BUDGET", user, product + ": " + reason);
    }

    public List<Map<String, Object>> budgets() {
        return jdbc.sql(
                        "SELECT product_line AS \"productLine\",user_id::text AS"
                                + " \"userId\",updated_at AS \"updatedAt\" FROM"
                                + " affiliate_budget_accounts ORDER BY product_line")
                .query()
                .listOfRows();
    }

    public void audit(long actor, String action, Long target, String detail) {
        jdbc.sql("INSERT INTO affiliate_audit(actor_id,action,target_id,detail) VALUES(?,?,?,?)")
                .params(actor, action, target, detail)
                .update();
    }
}
