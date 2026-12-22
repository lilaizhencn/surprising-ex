package com.surprising.gateway.provider.auth.repository;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CountryRepository {
    private final JdbcClient jdbc;

    public CountryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Country> enabled() {
        return jdbc.sql(
                        "SELECT code, flag, names->>'en' AS en, names->>'zh' AS zh FROM"
                                + " gateway_countries WHERE enabled ORDER BY names->>'en'")
                .query((rs, row) ->
                        new Country(
                                rs.getString("code"),
                                rs.getString("flag"),
                                Map.of("en", rs.getString("en"), "zh", rs.getString("zh"))))
                .list();
    }

    public boolean supported(String code) {
        return Boolean.TRUE.equals(
                jdbc.sql("SELECT EXISTS(SELECT 1 FROM gateway_countries WHERE code=? AND enabled)")
                        .params(code)
                        .query(Boolean.class)
                        .single());
    }

    public record Country(String code, String flag, Map<String, String> names) {}
}
