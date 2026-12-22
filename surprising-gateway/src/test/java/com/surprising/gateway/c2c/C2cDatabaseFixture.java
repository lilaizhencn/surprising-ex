package com.surprising.gateway.c2c;

import com.surprising.gateway.c2c.repository.C2cAdsRepository;
import com.surprising.gateway.c2c.repository.C2cAppealRepository;
import com.surprising.gateway.c2c.repository.C2cAttachmentRepository;
import com.surprising.gateway.c2c.repository.C2cConfigurationRepository;
import com.surprising.gateway.c2c.repository.C2cFundsRepository;
import com.surprising.gateway.c2c.repository.C2cMarketRepository;
import com.surprising.gateway.c2c.repository.C2cMerchantBondRepository;
import com.surprising.gateway.c2c.repository.C2cMerchantRepository;
import com.surprising.gateway.c2c.repository.C2cOrderEventRepository;
import com.surprising.gateway.c2c.repository.C2cOrdersRepository;
import com.surprising.gateway.c2c.repository.C2cPaymentAccountRepository;
import com.surprising.gateway.c2c.repository.C2cPaymentMethodRepository;
import com.surprising.gateway.c2c.repository.C2cQuoteRepository;
import com.surprising.gateway.c2c.repository.C2cRelationRepository;
import com.surprising.gateway.c2c.repository.C2cSubmissions;
import com.surprising.gateway.c2c.service.C2cAccessService;
import com.surprising.gateway.c2c.service.C2cAdService;
import com.surprising.gateway.c2c.service.C2cAdminAccessService;
import com.surprising.gateway.c2c.service.C2cAdminMarketService;
import com.surprising.gateway.c2c.service.C2cAttachmentService;
import com.surprising.gateway.c2c.service.C2cConversationService;
import com.surprising.gateway.c2c.service.C2cMarketService;
import com.surprising.gateway.c2c.service.C2cMerchantBondService;
import com.surprising.gateway.c2c.service.C2cMessageService;
import com.surprising.gateway.c2c.service.C2cOrderService;
import com.surprising.gateway.c2c.service.C2cPaymentAccountService;
import com.surprising.gateway.c2c.service.C2cProfileService;
import com.surprising.gateway.c2c.service.C2cQueryService;
import com.surprising.gateway.c2c.storage.C2cR2Storage;
import com.surprising.gateway.provider.auth.repository.GatewayUserRepository;
import com.surprising.gateway.provider.auth.service.ComplianceService;
import com.surprising.gateway.provider.auth.service.TotpService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/** 每个用例独占并清理自己的 schema，不改共享用户、币种或资金表。 */
final class C2cDatabaseFixture implements AutoCloseable {
    final JdbcTemplate jdbc;
    final TransactionTemplate transactions;
    private final String schema = "c2c_it_" + UUID.randomUUID().toString().replace("-", "");

    C2cDatabaseFixture() throws Exception {
        String url = System.getenv("INSTRUMENT_TEST_JDBC_URL");
        String user = System.getenv("INSTRUMENT_TEST_DB_USER"),
                password = System.getenv("INSTRUMENT_TEST_DB_PASSWORD");
        var admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        admin.execute("CREATE SCHEMA " + schema);
        var dataSource =
                new DriverManagerDataSource(
                        url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                        user,
                        password);
        // 测试使用 JDBC 构造器，取连接时也要加入当前 Spring 事务。
        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        try {
            jdbc.execute(
                    """
                    CREATE TABLE gateway_users(user_id BIGSERIAL PRIMARY KEY,username TEXT,email TEXT,phone TEXT,
                        display_name TEXT NOT NULL DEFAULT '',status_reason TEXT,frozen_until TIMESTAMPTZ,
                        password_hash TEXT NOT NULL DEFAULT 'TEST_ONLY',status TEXT NOT NULL DEFAULT 'NORMAL',
                        created_at TIMESTAMPTZ NOT NULL DEFAULT now(),updated_at TIMESTAMPTZ NOT NULL DEFAULT now())
                    """);
            String init = Files.readString(Path.of("../init.sql"));
            executeSection(init, "CREATE TABLE assets (", "\n);");
            for (String table :
                    List.of(
                            "gateway_user_kyc_profiles",
                            "gateway_admin_approval_requests",
                            "gateway_admin_operation_logs")) {
                executeSection(init, "CREATE TABLE IF NOT EXISTS " + table + " (", "\n);");
            }
            jdbc.execute(
                    "CREATE TABLE gateway_roles(role_id BIGSERIAL PRIMARY KEY,role_code TEXT UNIQUE"
                            + " NOT NULL)");
            jdbc.update(
                    "INSERT INTO gateway_roles(role_code)"
                            + " VALUES('ADMIN'),('SUPPORT'),('SUPER_ADMIN')");
            jdbc.execute(
                    "CREATE TABLE gateway_permissions(permission_id BIGSERIAL PRIMARY"
                            + " KEY,permission_code TEXT UNIQUE NOT NULL,permission_name"
                            + " TEXT,description TEXT)");
            jdbc.execute(
                    "CREATE TABLE gateway_role_permissions(role_id BIGINT,permission_id"
                            + " BIGINT,PRIMARY KEY(role_id,permission_id))");
            executeSection(
                    init,
                    "CREATE TABLE IF NOT EXISTS c2c_fund_intents (",
                    "EXECUTE FUNCTION c2c_protect_attachment();");
            executeSection(
                    init,
                    "CREATE TABLE IF NOT EXISTS c2c_merchant_bond_policy (",
                    "EXECUTE FUNCTION c2c_protect_merchant_bond();");
            executeSection(init, "CREATE OR REPLACE VIEW c2c_eligible_ads AS", ";");
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    private void executeSection(String init, String first, String last) {
        int start = init.indexOf(first);
        int end = init.indexOf(last, start);
        if (start < 0 || end < 0) throw new IllegalStateException("init.sql 缺少测试所需定义 " + first);
        jdbc.execute(init.substring(start, end + last.length()));
    }

    static C2cAdService ads(
            JdbcTemplate jdbc,
            C2cAdsRepository rows,
            C2cMarketService markets,
            C2cPaymentAccountService payments,
            C2cAccessService access,
            C2cFundsRepository funds,
            C2cSubmissions submissions) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cAdService(
                rows,
                markets,
                payments,
                access,
                funds,
                submissions,
                new GatewayUserRepository(sqlClient),
                new C2cMerchantRepository(sqlClient),
                new C2cPaymentMethodRepository(sqlClient));
    }

    static C2cOrderService orders(
            JdbcTemplate jdbc,
            C2cOrdersRepository rows,
            C2cAdsRepository ads,
            C2cMarketService markets,
            C2cPaymentAccountService payments,
            C2cAccessService access,
            C2cFundsRepository funds,
            C2cSubmissions submissions,
            ObjectMapper json) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cOrderService(
                rows,
                ads,
                markets,
                payments,
                access,
                funds,
                submissions,
                new GatewayUserRepository(sqlClient),
                new C2cQuoteRepository(sqlClient),
                new C2cOrderEventRepository(sqlClient, json),
                new C2cAttachmentRepository(sqlClient),
                new C2cAppealRepository(sqlClient),
                new C2cMerchantRepository(sqlClient),
                new C2cRelationRepository(sqlClient));
    }

    static C2cQueryService queries(
            JdbcTemplate jdbc,
            C2cAdsRepository ads,
            C2cOrdersRepository orders,
            C2cMarketService markets,
            C2cPaymentAccountService payments,
            ObjectMapper json,
            C2cSubmissions submissions) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cQueryService(
                ads,
                orders,
                markets,
                new C2cMarketRepository(sqlClient),
                payments,
                new C2cMerchantRepository(sqlClient),
                new C2cPaymentMethodRepository(sqlClient),
                new C2cPaymentAccountRepository(sqlClient),
                new C2cOrderEventRepository(sqlClient, json),
                new C2cAppealRepository(sqlClient),
                submissions);
    }

    static C2cConversationService conversations(JdbcTemplate jdbc, C2cOrdersRepository orders) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cConversationService(
                new com.surprising.gateway.c2c.repository.C2cConversationRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cMessageReadRepository(sqlClient),
                orders,
                new com.surprising.gateway.c2c.repository.C2cProfileRepository(sqlClient),
                new C2cRelationRepository(sqlClient),
                new GatewayUserRepository(sqlClient));
    }

    static C2cAttachmentService attachments(
            JdbcTemplate jdbc,
            C2cConversationService conversations,
            C2cOrdersRepository orders,
            C2cPaymentAccountService payments,
            C2cR2Storage storage,
            org.springframework.transaction.PlatformTransactionManager transactions) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cAttachmentService(
                new C2cAttachmentRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cMessageRepository(sqlClient),
                new GatewayUserRepository(sqlClient),
                conversations,
                orders,
                payments,
                storage,
                transactions,
                org.mockito.Mockito.mock(
                        com.surprising.gateway.provider.service.GatewayRequestLimits.class),
                org.mockito.Mockito.mock(
                        com.surprising.gateway.provider.service.UploadContentScanner.class));
    }

    static C2cMessageService messages(
            JdbcTemplate jdbc,
            C2cConversationService conversations,
            C2cAttachmentService attachments,
            ObjectMapper json) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cMessageService(
                new com.surprising.gateway.c2c.repository.C2cMessageRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cMessageReadRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cConversationRepository(sqlClient),
                new C2cOrderEventRepository(sqlClient, json),
                new GatewayUserRepository(sqlClient),
                conversations,
                attachments);
    }

    static C2cAdminMarketService adminMarkets(
            JdbcTemplate jdbc,
            C2cMarketService markets,
            C2cQueryService queries,
            C2cAdminAccessService access,
            com.surprising.gateway.provider.product.GatewayProductServices products) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cAdminMarketService(
                markets,
                queries,
                access,
                products,
                new C2cConfigurationRepository(sqlClient),
                new C2cMarketRepository(sqlClient),
                new com.surprising.asset.repository.AssetRepository(sqlClient),
                new C2cAdsRepository(sqlClient),
                new C2cPaymentMethodRepository(sqlClient),
                new C2cPaymentAccountRepository(sqlClient),
                new C2cFundsRepository(sqlClient));
    }

    static C2cMerchantBondService bonds(
            JdbcTemplate jdbc,
            C2cFundsRepository funds,
            C2cMarketService markets,
            C2cAccessService access,
            C2cAdminAccessService admin,
            com.surprising.gateway.provider.product.GatewayProductServices products) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cMerchantBondService(
                funds,
                markets,
                access,
                admin,
                products,
                new GatewayUserRepository(sqlClient),
                new com.surprising.asset.repository.AssetRepository(sqlClient),
                new C2cConfigurationRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cMerchantBondPolicyRepository(
                        sqlClient),
                new C2cMerchantBondRepository(sqlClient),
                new C2cMerchantRepository(sqlClient),
                new C2cAdsRepository(sqlClient),
                new C2cOrdersRepository(sqlClient));
    }

    static C2cProfileService profiles(
            JdbcTemplate jdbc,
            C2cAccessService access,
            ComplianceService compliance,
            GatewayUserRepository users,
            C2cOrdersRepository orders,
            C2cMarketService markets,
            ObjectMapper json) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cProfileService(
                access,
                compliance,
                users,
                orders,
                markets,
                new com.surprising.gateway.c2c.repository.C2cProfileRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cSecurityGrantRepository(sqlClient),
                new C2cMerchantRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cQuickReplyRepository(sqlClient),
                new C2cRelationRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cReportRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cPriceAlertRepository(sqlClient),
                new com.surprising.gateway.c2c.repository.C2cNotificationRepository(jdbc, json),
                new C2cFundsRepository(sqlClient));
    }

    static C2cPaymentAccountService payments(
            JdbcTemplate jdbc,
            TotpService secrets,
            ObjectMapper json,
            ComplianceService compliance,
            C2cAccessService access) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cPaymentAccountService(
                new C2cPaymentAccountRepository(sqlClient),
                new C2cPaymentMethodRepository(sqlClient),
                new C2cAdsRepository(sqlClient),
                new C2cAttachmentRepository(sqlClient),
                secrets,
                json,
                compliance,
                access);
    }

    static C2cMarketService markets(JdbcTemplate jdbc) {
        var sqlClient = JdbcClient.create(jdbc);
        return new C2cMarketService(
                new C2cConfigurationRepository(sqlClient),
                new C2cMarketRepository(sqlClient),
                new C2cMerchantBondRepository(sqlClient));
    }

    // Controlled Core fixture: a pre-existing approved merchant has already committed its bond.
    void seedMerchantBond(long userId) {
        jdbc.update(
                "INSERT INTO c2c_merchant_bond_policy(singleton,asset,amount_units,updated_by)"
                        + " VALUES(true,'USDT',100000000,9) ON CONFLICT DO NOTHING");
        jdbc.update(
                "INSERT INTO"
                    + " c2c_merchant_bonds(bond_id,user_id,request_id,asset,amount_units,status)"
                    + " VALUES(?,?,?,'USDT',100000000,'LOCKED')",
                UUID.randomUUID(),
                userId,
                UUID.randomUUID());
    }

    <T> T transaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    @Override
    public void close() {
        if (!schema.matches("c2c_it_[a-f0-9]{32}"))
            throw new IllegalStateException("fixture owner mismatch");
        jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }

    static final class CountingJdbc extends JdbcTemplate {
        int selects;

        CountingJdbc(DataSource source) {
            super(source);
        }

        @Override
        public <T> T query(
                org.springframework.jdbc.core.PreparedStatementCreator creator,
                org.springframework.jdbc.core.PreparedStatementSetter setter,
                org.springframework.jdbc.core.ResultSetExtractor<T> extractor) {
            selects++;
            return super.query(creator, setter, extractor);
        }
    }
}
