package com.surprising.gateway.provider.telegram.bot.repository;

import com.surprising.gateway.provider.telegram.bot.model.*;
import com.surprising.gateway.provider.telegram.bot.model.TelegramBotModels.*;
import com.surprising.jdbc.JdbcRows;
import com.surprising.trading.api.utils.Guards;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TelegramBotSecurityRepository {
    private final JdbcClient jdbc;

    public TelegramBotSecurityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<TelegramSecuritySettings> findSettings(long userId) {
        try {
            return jdbc.sql(
                            "SELECT user_id, security_mode, trade_pin_hash IS NOT NULL as has_pin,"
                                    + " preferred_language, updated_at FROM"
                                    + " gateway_user_telegram_security_settings WHERE user_id = ?")
                    .params(userId)
                    .query((rs, n) -> mapRow(rs, true))
                    .optional();
        } catch (Exception ex) {
            return jdbc.sql(
                            "SELECT user_id, security_mode, trade_pin_hash IS NOT NULL as has_pin,"
                                + " updated_at FROM gateway_user_telegram_security_settings WHERE"
                                + " user_id = ?")
                    .params(userId)
                    .query((rs, n) -> mapRow(rs, false))
                    .optional();
        }
    }

    public Optional<String> findTradePinHash(long userId) {
        return jdbc.sql(
                        "SELECT trade_pin_hash FROM gateway_user_telegram_security_settings WHERE"
                                + " user_id = ?")
                .params(userId)
                .query((rs, n) -> rs.getString("trade_pin_hash"))
                .optional()
                .filter(h -> Guards.hasText(h));
    }

    public void upsertMode(long userId, TelegramSecurityMode mode, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_user_telegram_security_settings(user_id,"
                            + " security_mode, updated_at) VALUES (?, ?, ?) ON CONFLICT (user_id)"
                            + " DO UPDATE SET security_mode = EXCLUDED.security_mode, updated_at ="
                            + " EXCLUDED.updated_at")
                .params(userId, mode.name(), JdbcRows.timestamp(now))
                .update();
    }

    public void upsertTradePin(long userId, String pinHash, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_user_telegram_security_settings(user_id,"
                                + " security_mode, trade_pin_hash, updated_at) VALUES (?,"
                                + " 'TRADE_PASSWORD', ?, ?) ON CONFLICT (user_id) DO UPDATE SET"
                                + " trade_pin_hash = EXCLUDED.trade_pin_hash, updated_at ="
                                + " EXCLUDED.updated_at")
                .params(userId, pinHash, JdbcRows.timestamp(now))
                .update();
    }

    public void upsertLanguage(long userId, String languageCode, Instant now) {
        jdbc.sql(
                        "INSERT INTO gateway_user_telegram_security_settings(user_id,"
                                + " security_mode, preferred_language, updated_at) VALUES (?,"
                                + " 'CONFIRM_ONLY', ?, ?) ON CONFLICT (user_id) DO UPDATE SET"
                                + " preferred_language = EXCLUDED.preferred_language, updated_at ="
                                + " EXCLUDED.updated_at")
                .params(userId, languageCode, JdbcRows.timestamp(now))
                .update();
    }

    private static TelegramSecuritySettings mapRow(ResultSet rs, boolean withLang)
            throws SQLException {
        String lang = null;
        if (withLang) {
            try {
                lang = rs.getString("preferred_language");
            } catch (SQLException ignored) {
            }
        }
        return new TelegramSecuritySettings(
                rs.getLong("user_id"),
                TelegramSecurityMode.fromString(rs.getString("security_mode")),
                rs.getBoolean("has_pin"),
                lang,
                rs.getTimestamp("updated_at").toInstant());
    }
}
