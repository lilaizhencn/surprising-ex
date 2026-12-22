package com.surprising.gateway.c2c.repository;

import com.surprising.gateway.c2c.model.C2cModels.C2cPaymentMethod;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 只访问 c2c_payment_methods。 */
@Repository
public class C2cPaymentMethodRepository {
    private final JdbcClient jdbc;

    public C2cPaymentMethodRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<C2cPaymentMethod> list(boolean enabledOnly) {
        return jdbc.sql("SELECT * FROM c2c_payment_methods WHERE NOT ? OR enabled ORDER BY code")
                .params(enabledOnly)
                .query(this::read)
                .list();
    }

    public Set<String> enabledCodes(String fiat) {
        return new HashSet<>(
                jdbc.sql("SELECT code FROM c2c_payment_methods WHERE enabled AND ?=ANY(currencies)")
                        .params(fiat)
                        .query(String.class)
                        .list());
    }

    public Optional<C2cPaymentMethod> available(String code, String fiat) {
        return jdbc.sql(
                        "SELECT * FROM c2c_payment_methods WHERE code=? AND enabled AND"
                                + " ?=ANY(currencies)")
                .params(code, fiat)
                .query(this::read)
                .optional();
    }

    public Optional<C2cPaymentMethod> find(String code) {
        return jdbc.sql("SELECT * FROM c2c_payment_methods WHERE code=?")
                .params(code)
                .query(this::read)
                .optional();
    }

    public void insert(C2cPaymentMethod method) {
        jdbc.sql(
                        "INSERT INTO c2c_payment_methods(code, label, enabled, currencies,"
                            + " requires_bank_name, supports_qr) VALUES(?, ?, ?, ?::text[], ?, ?)")
                .params(
                        method.code(),
                        method.label(),
                        method.enabled(),
                        "{" + String.join(",", method.currencies()) + "}",
                        method.requiresBankName(),
                        method.supportsQr())
                .update();
    }

    public void update(C2cPaymentMethod method) {
        jdbc.sql(
                        "UPDATE c2c_payment_methods SET label=?, enabled=?, currencies=?::text[],"
                                + " requires_bank_name=?, supports_qr=?, revision=revision+1 WHERE"
                                + " code=?")
                .params(
                        method.label(),
                        method.enabled(),
                        "{" + String.join(",", method.currencies()) + "}",
                        method.requiresBankName(),
                        method.supportsQr(),
                        method.code())
                .update();
    }

    private C2cPaymentMethod read(ResultSet r, int n) throws SQLException {
        return new C2cPaymentMethod(
                r.getString("code"),
                r.getString("label"),
                r.getBoolean("enabled"),
                Arrays.asList((String[]) r.getArray("currencies").getArray()),
                r.getBoolean("requires_bank_name"),
                r.getBoolean("supports_qr"),
                r.getLong("revision"));
    }
}
