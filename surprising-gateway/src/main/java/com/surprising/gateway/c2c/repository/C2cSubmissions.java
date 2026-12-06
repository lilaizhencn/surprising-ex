package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.exception.C2cProblem;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.trading.api.utils.Guards;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 新建广告/订单的持久接收凭据；GET 不重发资金命令，停止操作与业务提交争用同一行锁。 */
@Repository
public class C2cSubmissions {
    public record Submission(
            long userId,
            String key,
            String kind,
            String hash,
            String status,
            UUID resultId,
            String errorCode,
            String errorMessage) {}

    private final JpaSqlOperations jdbc;

    public C2cSubmissions(JpaSqlOperations jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Submission admit(long userId, String key, String kind, String hash) {
        jdbc.update(
                "INSERT INTO c2c_submissions(user_id, request_key, kind, request_hash) VALUES(?, ?,"
                        + " ?, ?) ON CONFLICT(user_id, request_key) DO NOTHING",
                userId,
                key,
                kind,
                hash);
        return matching(get(userId, key, false), kind, hash);
    }

    public Submission get(long userId, String key, boolean lock) {
        return jdbc.queryOptional(
                        "SELECT user_id, request_key AS key, kind, request_hash AS hash, status,"
                                + " result_id, error_code, error_message FROM c2c_submissions WHERE"
                                + " user_id=? AND request_key=?"
                                + (lock ? " FOR UPDATE" : ""),
                        Submission.class,
                        userId,
                        key)
                .orElse(null);
    }

    public Submission lookup(long userId, String key, String kind, String hash) {
        return matching(get(userId, key, false), kind, hash);
    }

    public Submission begin(long userId, String key, String kind, String hash) {
        var value = matching(get(userId, key, true), kind, hash);
        Guards.rejectStateIf(value == null, "原请求尚未持久接收");
        if (value.status().equals("REJECTED"))
            throw C2cProblem.conflict(
                    value.errorMessage() == null ? "原请求已停止" : value.errorMessage());
        return value;
    }

    public void succeed(long userId, String key, UUID resultId) {
        if (jdbc.update(
                        "UPDATE c2c_submissions SET status='SUCCEEDED', result_id=?,"
                                + " updated_at=now() WHERE user_id=? AND request_key=? AND"
                                + " status='PROCESSING'",
                        resultId,
                        userId,
                        key)
                != 1) throw C2cProblem.conflict("原请求提交状态已变更");
    }

    @Transactional
    public void reject(
            long userId, String key, String kind, String hash, String code, String message) {
        var row = matching(get(userId, key, true), kind, hash);
        if (row == null || !row.status().equals("PROCESSING")) return;
        if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,79}"))
            throw new IllegalArgumentException("拒绝原因无效");
        String text =
                message == null ? "请求未被接受" : message.substring(0, Math.min(240, message.length()));
        jdbc.update(
                "UPDATE c2c_submissions SET status='REJECTED', error_code=?, error_message=?,"
                    + " updated_at=now() WHERE user_id=? AND request_key=? AND status='PROCESSING'",
                code,
                text,
                userId,
                key);
    }

    @Transactional
    public Submission stop(long userId, String key, String kind, String hash) {
        jdbc.update(
                """
                INSERT INTO c2c_submissions(user_id, request_key, kind, request_hash, status, error_code, error_message)
                VALUES(?, ?, ?, ?, 'REJECTED', 'REQUEST_STOPPED', '原请求已停止，未重新提交') ON CONFLICT(user_id, request_key) DO NOTHING
                """,
                userId,
                key,
                kind,
                hash);
        var row = matching(get(userId, key, true), kind, hash);
        if (row.status().equals("PROCESSING")) {
            jdbc.update(
                    "UPDATE c2c_submissions SET status='REJECTED', error_code='REQUEST_STOPPED',"
                            + " error_message='原请求已停止，未重新提交', updated_at=now() WHERE user_id=? AND"
                            + " request_key=? AND status='PROCESSING'",
                    userId,
                    key);
        }
        return get(userId, key, false);
    }

    @Transactional
    public void expireUnstarted(int limit) {
        jdbc.update(
                """
                UPDATE c2c_submissions SET status='REJECTED', error_code='REQUEST_EXPIRED', error_message='原请求未完成接收，未重新提交', updated_at=now()
                WHERE (user_id, request_key) IN (
                    SELECT user_id, request_key FROM c2c_submissions WHERE status='PROCESSING' AND created_at<now()-interval '2 minutes'
                    ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED)
                """,
                limit);
    }

    private static Submission matching(Submission row, String kind, String hash) {
        if (row != null && (!row.kind().equals(kind) || !row.hash().equals(hash)))
            throw C2cProblem.conflict("原请求内容不匹配");
        return row;
    }
}
