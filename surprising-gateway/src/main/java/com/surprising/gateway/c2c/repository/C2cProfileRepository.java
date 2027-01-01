package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cProfileRows.Profile;
import com.surprising.jdbc.JdbcRows;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_profiles，验证设置的共享锁由调用方事务持有。 */
@Repository
public class C2cProfileRepository {
    private final JdbcClient jdbc;

    public C2cProfileRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Integer> verificationMinutesWithShareLock(long userId) {
        return jdbc.sql("SELECT verification_minutes FROM c2c_profiles WHERE user_id=? FOR SHARE")
                .params(userId)
                .query(Integer.class)
                .optional();
    }

    public Optional<Profile> find(long userId, boolean lock) {
        return jdbc.sql(
                        "SELECT *, receive_strangers AS strangers FROM c2c_profiles WHERE user_id=?"
                                + (lock ? " FOR UPDATE" : ""))
                .params(userId)
                .query(JdbcRows.mapperFor(Profile.class))
                .optional();
    }

    public boolean isBlacklisted(long userId) {
        return Boolean.TRUE.equals(
                jdbc.sql(
                                "SELECT COALESCE((SELECT blacklisted FROM c2c_profiles WHERE"
                                        + " user_id=?), false)")
                        .params(userId)
                        .query(Boolean.class)
                        .single());
    }

    public int recordTimeoutStrike(long userId) {
        Integer strikes =
                jdbc.sql(
                                """
                                INSERT INTO c2c_profiles(user_id, nickname, timeout_strikes, blacklisted, blacklist_reason)
                                VALUES(?, ?, 1, false, NULL)
                                ON CONFLICT (user_id) DO UPDATE SET
                                    timeout_strikes = c2c_profiles.timeout_strikes + 1,
                                    blacklisted = CASE WHEN c2c_profiles.timeout_strikes + 1 >= 2 THEN true ELSE c2c_profiles.blacklisted END,
                                    blacklist_reason = CASE WHEN c2c_profiles.timeout_strikes + 1 >= 2
                                        THEN '累计超过一次 C2C 订单超时未付款或未确认，已被系统限制下单' ELSE c2c_profiles.blacklist_reason END,
                                    updated_at = now()
                                RETURNING timeout_strikes
                                """)
                        .params(userId, "用户" + userId)
                        .query(Integer.class)
                        .single();
        return strikes == null ? 1 : strikes;
    }

    public void blacklistUser(long userId, String reason) {
        jdbc.sql(
                        """
                        INSERT INTO c2c_profiles(user_id, nickname, timeout_strikes, blacklisted, blacklist_reason)
                        VALUES(?, ?, 2, true, ?)
                        ON CONFLICT (user_id) DO UPDATE SET
                            blacklisted = true,
                            blacklist_reason = EXCLUDED.blacklist_reason,
                            unblock_appeal_status = NULL,
                            updated_at = now()
                        """)
                .params(userId, "用户" + userId, reason)
                .update();
    }

    public void submitUnblockAppeal(long userId, String reason) {
        jdbc.sql(
                        "UPDATE c2c_profiles SET unblock_appeal_status='PENDING',"
                            + " unblock_appeal_reason=?, unblock_review_note=NULL, updated_at=now()"
                            + " WHERE user_id=?")
                .params(reason, userId)
                .update();
    }

    public void reviewUnblockAppeal(long userId, boolean approve, String reviewNote) {
        jdbc.sql(
                        approve
                                ? "UPDATE c2c_profiles SET blacklisted=false, timeout_strikes=0,"
                                      + " blacklist_reason=NULL, unblock_appeal_status='APPROVED',"
                                      + " unblock_review_note=?, updated_at=now() WHERE user_id=?"
                                : "UPDATE c2c_profiles SET unblock_appeal_status='REJECTED',"
                                      + " unblock_review_note=?, updated_at=now() WHERE user_id=?")
                .params(reviewNote, userId)
                .update();
    }

    public List<Map<String, Object>> adminBlacklistAppeals(String status, int limit, int offset) {
        return jdbc.sql(
                        """
                        SELECT user_id, nickname, timeout_strikes, blacklisted, blacklist_reason,
                            unblock_appeal_status, unblock_appeal_reason, unblock_review_note, updated_at
                        FROM c2c_profiles
                        WHERE (blacklisted = true OR unblock_appeal_status IS NOT NULL) AND (CAST(? AS text) IS NULL OR unblock_appeal_status = ?)
                        ORDER BY updated_at DESC, user_id DESC LIMIT ? OFFSET ?
                        """)
                .params(status, status, limit, offset)
                .query((r, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("userId", Long.toString(r.getLong("user_id")));
                    row.put("nickname", r.getString("nickname"));
                    row.put("timeoutStrikes", r.getInt("timeout_strikes"));
                    row.put("blacklisted", r.getBoolean("blacklisted"));
                    row.put("blacklistReason", r.getString("blacklist_reason"));
                    String appealStatus = r.getString("unblock_appeal_status");
                    row.put("status", Objects.requireNonNullElse(appealStatus, "BLACKLISTED"));
                    row.put("appealReason", r.getString("unblock_appeal_reason"));
                    row.put("reviewNote", r.getString("unblock_review_note"));
                    row.put("updatedAt", r.getTimestamp("updated_at").toInstant().toString());
                    return row;
                })
                .list();
    }

    public void insert(long userId, String nickname, boolean strangers, int minutes) {
        jdbc.sql(
                        "INSERT INTO c2c_profiles(user_id, nickname, receive_strangers,"
                                + " verification_minutes) VALUES(?, ?, ?, ?)")
                .params(userId, nickname, strangers, minutes)
                .update();
    }

    public void update(long userId, String nickname, boolean strangers, int minutes) {
        jdbc.sql(
                        "UPDATE c2c_profiles SET nickname=?, receive_strangers=?,"
                            + " verification_minutes=?, revision=revision+1, updated_at=now() WHERE"
                            + " user_id=?")
                .params(nickname, strangers, minutes, userId)
                .update();
    }
}
