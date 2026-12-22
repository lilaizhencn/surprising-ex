package com.surprising.jdbc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.surprising.affiliate.config.AffiliateDatabase;
import com.surprising.affiliate.config.AffiliateProperties;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.FeeSnapshot;
import com.surprising.gateway.provider.model.CustodyWithdrawalModels.WithdrawalRecord;
import com.surprising.gateway.provider.notification.repository.NotificationPreferenceRepository;
import com.surprising.gateway.provider.notification.repository.UserDeviceTokenRepository;
import com.surprising.gateway.provider.repository.CustodyWithdrawalFeeRepository;
import com.surprising.price.common.PriceLeaseRepository;
import com.surprising.price.common.PriceSequenceRepository;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named = "INSTRUMENT_TEST_JDBC_URL", matches = ".+")
class JdbcRepositoryPostgresTest {
    private final DriverManagerDataSource source =
            new DriverManagerDataSource(
                    System.getenv("INSTRUMENT_TEST_JDBC_URL"),
                    System.getenv("INSTRUMENT_TEST_DB_USER"),
                    System.getenv("INSTRUMENT_TEST_DB_PASSWORD"));
    private final JdbcTemplate template = new JdbcTemplate(source);
    private final JdbcClient jdbc = JdbcClient.create(template);
    private final TransactionTemplate transaction =
            new TransactionTemplate(new DataSourceTransactionManager(source));

    @Test
    void preferencesAndDeviceOwnershipUseTheTransactionConnection() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            template.execute(
                    """
                    CREATE TEMP TABLE gateway_user_device_tokens (
                      token_id bigserial, user_id bigint, device_token text, platform text, device_name text, locale text,
                      enabled boolean, last_active_at timestamptz, created_at timestamptz, updated_at timestamptz,
                      UNIQUE(user_id, device_token)) ON COMMIT DROP
                    """);
            template.execute(
                    """
                    CREATE TEMP TABLE gateway_user_notification_preferences (
                      user_id bigint PRIMARY KEY, market_volatility_push boolean, market_volatility_in_app boolean,
                      market_volatility_threshold_pct numeric(5,2), security_login_push boolean, security_login_email boolean,
                      trading_fill_push boolean, trading_fill_in_app boolean, liquidation_risk_push boolean, liquidation_risk_in_app boolean,
                      asset_transfer_push boolean, asset_transfer_in_app boolean, c2c_order_push boolean, c2c_order_in_app boolean,
                      created_at timestamptz, updated_at timestamptz) ON COMMIT DROP
                    """);
            var preferences = new NotificationPreferenceRepository(jdbc);
            var now = Instant.parse("2026-01-01T00:00:00Z");
            preferences.upsert(preferences.findByUserId(1), now);
            preferences.upsert(preferences.findByUserId(1), now.plusSeconds(1));
            assertThat(preferences.findByUserId(1).updatedAt()).isEqualTo(now.plusSeconds(1));
            assertThat(preferences.findVolatilityAlertUserIds(new BigDecimal("5.00"), 10))
                    .containsExactly(1L);
            var devices = new UserDeviceTokenRepository(jdbc);
            devices.upsertToken(1, "abc", "ios", "phone", null, now);
            devices.upsertToken(1, "abc", "ios", null, null, now);
            assertThat(devices.findActiveTokens(1).getFirst().deviceName()).isEqualTo("phone");
            devices.upsertToken(2, "abc", "android", null, null, now);
            assertThat(devices.findActiveTokens(1)).isEmpty();
            assertThat(devices.findUserDevices(1).getFirst().enabled()).isFalse();
            assertThat(devices.unregisterToken(2, "abc", now)).isTrue();
            assertThat(devices.findActiveTokens(2)).isEmpty();
        });
    }

    @Test
    void repeatedWithdrawalCanOnlyRecognizeTheSameFee() {
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            template.execute(
                    "CREATE TEMP TABLE gateway_wallet_withdrawal_fees (withdrawal_id uuid primary"
                        + " key,user_id bigint,asset_symbol text,fee_units bigint) ON COMMIT DROP");
            var fees = new CustodyWithdrawalFeeRepository(jdbc);
            var withdrawal = mock(WithdrawalRecord.class);
            when(withdrawal.withdrawalId()).thenReturn(UUID.randomUUID());
            when(withdrawal.userId()).thenReturn(42L);
            when(withdrawal.assetSymbol()).thenReturn("USDT");
            when(withdrawal.fees()).thenReturn(new FeeSnapshot("1", 100, "9", 900, 1, 1));
            fees.recognize(withdrawal);
            fees.recognize(withdrawal);
            when(withdrawal.userId()).thenReturn(43L);
            assertThatThrownBy(() -> fees.recognize(withdrawal))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("conflicts");
            assertThat(
                            jdbc.sql("SELECT fee_units FROM gateway_wallet_withdrawal_fees")
                                    .query(Long.class)
                                    .single())
                    .isEqualTo(100L);
        });
    }

    @Test
    void leaseOwnershipAndSequenceRollBackTogether() {
        var module = UUID.randomUUID().toString();
        var leases = new PriceLeaseRepository(jdbc);
        var sequences = new PriceSequenceRepository(jdbc);
        for (int i = 0; i < 2; i++) {
            transaction.executeWithoutResult(tx -> {
                tx.setRollbackOnly();
                template.execute(
                        "CREATE TEMP TABLE price_symbol_leases (module text, instrument_id text,"
                                + " owner_id text, lease_until timestamptz, updated_at timestamptz,"
                                + " PRIMARY KEY(module,instrument_id)) ON COMMIT DROP");
                template.execute(
                        "CREATE TEMP TABLE price_symbol_sequences (module text, instrument_id text,"
                                + " sequence bigint, updated_at timestamptz, PRIMARY"
                                + " KEY(module,instrument_id)) ON COMMIT DROP");
                assertThat(leases.acquire(module, "1", "A", Duration.ofMinutes(1))).isTrue();
                assertThat(leases.acquire(module, "1", "B", Duration.ofMinutes(1))).isFalse();
                assertThat(sequences.next(module, "1")).isEqualTo(1L);
                assertThat(sequences.next(module, "1")).isEqualTo(2L);
            });
        }
    }

    @Test
    void affiliateTimeoutIsLocalAndSharesSpringTransaction() {
        var settings = new AffiliateProperties();
        settings.setQueryTimeoutSeconds(1);
        var affiliate = new AffiliateDatabase(template, settings);
        transaction.executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            assertThat(
                            affiliate
                                    .jdbc()
                                    .sql("SELECT pg_backend_pid()")
                                    .query(Integer.class)
                                    .single())
                    .isEqualTo(jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single());
        });
        assertThatThrownBy(() -> affiliate.jdbc().sql("SELECT pg_sleep(3)").query().listOfRows())
                .isInstanceOf(QueryTimeoutException.class);
        assertThat(template.getQueryTimeout()).isEqualTo(-1);
    }
}
