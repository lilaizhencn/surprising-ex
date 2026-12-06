package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cProfileRows.Profile;
import com.surprising.jpa.JpaSqlOperations;
import java.util.*;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_profiles，验证设置的共享锁由调用方事务持有。 */
@Repository
public class C2cProfileRepository {
    private final JpaSqlOperations jdbc;

    public C2cProfileRepository(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Integer> verificationMinutesWithShareLock(long userId) {
        return jdbc.queryOptional(
                "SELECT verification_minutes FROM c2c_profiles WHERE user_id=? FOR SHARE",
                Integer.class,
                userId);
    }

    public Optional<Profile> find(long userId, boolean lock) {
        return jdbc.queryOptional(
                "SELECT *, receive_strangers AS strangers FROM c2c_profiles WHERE user_id=?"
                        + (lock ? " FOR UPDATE" : ""),
                Profile.class,
                userId);
    }

    public boolean isBlacklisted(long userId) {
        return Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT COALESCE((SELECT blacklisted FROM c2c_profiles WHERE user_id=?),"
                                + " false)",
                        Boolean.class,
                        userId));
    }

    public int recordTimeoutStrike(long userId) {
        Integer strikes =
                jdbc.queryForObject(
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
                        """,
                        Integer.class,
                        userId,
                        "用户" + userId);
        return strikes == null ? 1 : strikes;
    }

    public void submitUnblockAppeal(long userId, String reason) {
        jdbc.update(
                "UPDATE c2c_profiles SET unblock_appeal_status='PENDING', unblock_appeal_reason=?,"
                        + " unblock_review_note=NULL, updated_at=now() WHERE user_id=?",
                reason,
                userId);
    }

    public void reviewUnblockAppeal(long userId, boolean approve, String reviewNote) {
        jdbc.update(
                approve
                        ? "UPDATE c2c_profiles SET blacklisted=false, timeout_strikes=0,"
                                + " blacklist_reason=NULL, unblock_appeal_status='APPROVED',"
                                + " unblock_review_note=?, updated_at=now() WHERE user_id=?"
                        : "UPDATE c2c_profiles SET unblock_appeal_status='REJECTED',"
                                + " unblock_review_note=?, updated_at=now() WHERE user_id=?",
                reviewNote,
                userId);
    }

    public List<Map<String, Object>> adminBlacklistAppeals(String status, int limit, int offset) {
        return jdbc.query(
                """
                SELECT user_id, nickname, timeout_strikes, blacklisted, blacklist_reason,
                    unblock_appeal_status, unblock_appeal_reason, unblock_review_note, updated_at
                FROM c2c_profiles
                WHERE (blacklisted = true OR unblock_appeal_status IS NOT NULL) AND (CAST(? AS text) IS NULL OR unblock_appeal_status = ?)
                ORDER BY updated_at DESC, user_id DESC LIMIT ? OFFSET ?
                """,
                (r, n) -> {
                    var row = new LinkedHashMap<String, Object>();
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
                },
                status,
                status,
                limit,
                offset);
    }

    public void insert(long userId, String nickname, boolean strangers, int minutes) {
        jdbc.update(
                "INSERT INTO c2c_profiles(user_id, nickname, receive_strangers,"
                        + " verification_minutes) VALUES(?, ?, ?, ?)",
                userId,
                nickname,
                strangers,
                minutes);
    }

    public void update(long userId, String nickname, boolean strangers, int minutes) {
        jdbc.update(
                "UPDATE c2c_profiles SET nickname=?, receive_strangers=?, verification_minutes=?,"
                        + " revision=revision+1, updated_at=now() WHERE user_id=?",
                nickname,
                strangers,
                minutes,
                userId);
    }
}
