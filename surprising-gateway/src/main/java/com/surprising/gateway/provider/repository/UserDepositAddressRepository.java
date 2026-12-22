package com.surprising.gateway.provider.repository;

import com.surprising.jdbc.JdbcRows;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 用户充值地址本地持久化仓储。实现 0 外部穿透读取，同时保持与 Custody 托管端的确定性公链映射一致。 */
@Repository
public class UserDepositAddressRepository {
    private static final String COLS =
            "id, user_id, network_code, address_family, address, memo, address_version, created_at,"
                    + " updated_at";
    private static final RowMapper<UserDepositAddressRecord> ROW_MAPPER =
            (rs, rowNum) ->
                    new UserDepositAddressRecord(
                            rs.getLong("id"),
                            rs.getLong("user_id"),
                            rs.getString("network_code"),
                            rs.getString("address_family"),
                            rs.getString("address"),
                            rs.getString("memo"),
                            rs.getLong("address_version"),
                            JdbcRows.toInstant(rs, "created_at"),
                            JdbcRows.toInstant(rs, "updated_at"));
    private final JdbcClient jdbc;

    public UserDepositAddressRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserDepositAddressRecord> find(
            long userId, String networkCode, long addressVersion) {
        return jdbc
                .sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_deposit_addresses WHERE user_id = ? AND"
                                + " network_code = ? AND address_version = ?")
                .params(userId, networkCode, addressVersion)
                .query(ROW_MAPPER)
                .list()
                .stream()
                .findFirst();
    }

    public Optional<UserDepositAddressRecord> findByFamily(
            long userId, String addressFamily, long addressVersion) {
        return jdbc
                .sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_deposit_addresses WHERE user_id = ? AND"
                                + " address_family = ? AND address_version = ? ORDER BY id ASC"
                                + " LIMIT 1")
                .params(userId, addressFamily, addressVersion)
                .query(ROW_MAPPER)
                .list()
                .stream()
                .findFirst();
    }

    public List<UserDepositAddressRecord> listByUser(long userId) {
        return jdbc.sql(
                        "SELECT "
                                + COLS
                                + " FROM gateway_user_deposit_addresses WHERE user_id = ? ORDER BY"
                                + " id ASC")
                .params(userId)
                .query(ROW_MAPPER)
                .list();
    }

    public UserDepositAddressRecord save(
            long userId,
            String networkCode,
            String addressFamily,
            String address,
            String memo,
            long addressVersion) {
        Timestamp now = Timestamp.from(Instant.now());
        return jdbc.sql(
                        """
                        INSERT INTO gateway_user_deposit_addresses (user_id, network_code, address_family, address, memo, address_version, created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (user_id, network_code, address_version) DO UPDATE SET
                            address = EXCLUDED.address, memo = EXCLUDED.memo, address_family = EXCLUDED.address_family, updated_at = EXCLUDED.updated_at
                        RETURNING\
                        """
                                + " "
                                + COLS)
                .params(
                        userId,
                        networkCode,
                        addressFamily,
                        address,
                        Objects.requireNonNullElse(memo, ""),
                        addressVersion,
                        now,
                        now)
                .query(ROW_MAPPER)
                .single();
    }
}
