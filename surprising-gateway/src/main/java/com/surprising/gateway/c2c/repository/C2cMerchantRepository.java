package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cAdminRows.Merchant;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.jdbc.JdbcRows;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 负责 c2c_merchants，后台关联读取只返回审核需要的脱敏投影。 */
@Repository
public class C2cMerchantRepository {
    private final JdbcClient jdbc;

    public C2cMerchantRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 单个商家为根，关联唯一档案和订单统计只用于公开资料展示；不读取付款或KYC原件。 */
    public Optional<C2cMerchantStats> stats(long userId) {
        return jdbc.sql(
                        """
                        SELECT c.user_id, COALESCE(p.nickname,'商家'||right(c.user_id::text,6)) AS nickname, c.status, c.tier,
                            c.premium_verified, c.freeze_compensation,
                            count(o.order_id) FILTER(WHERE o.status='COMPLETED' AND o.completed_at>=now()-interval '30 days') AS completed,
                            count(o.order_id) FILTER(WHERE o.status IN ('COMPLETED','CANCELED','EXPIRED') AND COALESCE(o.completed_at,o.canceled_at)>=now()-interval '30 days') AS ended,
                            count(o.order_id) FILTER(WHERE o.status='COMPLETED') AS total,
                            avg(EXTRACT(EPOCH FROM o.paid_at-(o.payment_expires_at-o.payment_window_seconds*interval '1 second'))) FILTER(WHERE o.status='COMPLETED') AS paid_seconds,
                            avg(EXTRACT(EPOCH FROM o.completed_at-o.paid_at)) FILTER(WHERE o.status='COMPLETED') AS released_seconds
                        FROM c2c_merchants c LEFT JOIN c2c_profiles p USING(user_id)
                        LEFT JOIN c2c_orders o ON o.buyer_user_id=c.user_id OR o.seller_user_id=c.user_id
                        WHERE c.user_id=? GROUP BY c.user_id, p.nickname, c.status, c.tier, c.premium_verified, c.freeze_compensation
                        """)
                .params(userId)
                .query(JdbcRows.mapperFor(C2cMerchantStats.class))
                .optional();
    }

    public boolean approved(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT EXISTS(SELECT 1 FROM c2c_merchants WHERE user_id=? AND"
                                        + " status='APPROVED')")
                        .params(userId)
                        .query(Boolean.class)
                        .single());
    }

    public Optional<C2cMerchant> find(long userId, boolean lock) {
        return jdbc.sql(
                        "SELECT *, application_text AS application FROM c2c_merchants WHERE"
                                + " user_id=?"
                                + (lock ? " FOR UPDATE" : ""))
                .params(userId)
                .query(JdbcRows.mapperFor(C2cMerchant.class))
                .optional();
    }

    public void review(long userId, String status, String tier, String reason, long reviewer) {
        jdbc.sql(
                        "UPDATE c2c_merchants SET status=?, tier=?, review_reason=?, reviewed_by=?,"
                                + " reviewed_at=now(), revision=revision+1, updated_at=now() WHERE"
                                + " user_id=?")
                .params(status, tier, reason, reviewer, userId)
                .update();
    }

    public void updateAttributes(
            long userId, boolean premiumVerified, boolean freezeCompensation, String bdContact) {
        jdbc.sql(
                        "UPDATE c2c_merchants SET premium_verified=?, freeze_compensation=?,"
                                + " bd_contact=?, revision=revision+1, updated_at=now() WHERE"
                                + " user_id=?")
                .params(premiumVerified, freezeCompensation, bdContact, userId)
                .update();
    }

    /** 以商家为分页根，一次读取昵称、KYC状态、最新质押及其资产精度用于审核列表。 */
    public List<Merchant> adminPage(String status, Long userId, int count, int offset) {
        return jdbc.sql(
                        """
                        SELECT c.*, c.application_text AS application, COALESCE(p.nickname,'用户'||right(c.user_id::text,6)) AS nickname,
                            k.status AS kyc_status, k.expires_at AS kyc_expires_at, b.status AS bond_status,
                            b.asset AS bond_asset, b.amount_units AS bond_units, ba.scale_units AS bond_scale
                        FROM c2c_merchants c LEFT JOIN c2c_profiles p USING(user_id)
                        LEFT JOIN gateway_user_kyc_profiles k USING(user_id)
                        LEFT JOIN LATERAL(SELECT * FROM c2c_merchant_bonds WHERE user_id=c.user_id ORDER BY created_at DESC, bond_id DESC LIMIT 1) b ON true
                        LEFT JOIN assets ba ON ba.asset=b.asset
                        WHERE (CAST(? AS text) IS NULL OR c.status=?) AND (CAST(? AS bigint) IS NULL OR c.user_id=?)
                        ORDER BY c.updated_at DESC, c.user_id DESC LIMIT ? OFFSET ?
                        """)
                .params(status, status, userId, userId, count, offset)
                .query(JdbcRows.mapperFor(Merchant.class))
                .list();
    }

    public void apply(long userId, String application) {
        apply(userId, application, null, null);
    }

    public void apply(long userId, String application, String targetFiat, String targetAsset) {
        jdbc.sql(
                        "INSERT INTO c2c_merchants(user_id, application_text, target_fiat,"
                                + " target_asset) VALUES(?, ?, ?, ?)")
                .params(userId, application, targetFiat, targetAsset)
                .update();
    }

    public void reapply(long userId, String application) {
        reapply(userId, application, null, null);
    }

    public void reapply(long userId, String application, String targetFiat, String targetAsset) {
        jdbc.sql(
                        """
                        UPDATE c2c_merchants SET status='PENDING', application_text=?, target_fiat=?, target_asset=?,
                            review_reason=NULL, reviewed_by=NULL, reviewed_at=NULL, revision=revision+1, updated_at=now() WHERE user_id=?
                        """)
                .params(application, targetFiat, targetAsset, userId)
                .update();
    }

    public void withdraw(long userId) {
        jdbc.sql(
                        "UPDATE c2c_merchants SET status='WITHDRAWN', revision=revision+1,"
                                + " updated_at=now() WHERE user_id=?")
                .params(userId)
                .update();
    }
}
