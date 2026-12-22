package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.surprising.account.provider.service.AccountCommandGateway;
import com.surprising.gateway.c2c.controller.C2cController;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.repository.C2cAdsRepository;
import com.surprising.gateway.c2c.repository.C2cFundsRepository;
import com.surprising.gateway.c2c.repository.C2cOrdersRepository;
import com.surprising.gateway.c2c.repository.C2cSubmissions;
import com.surprising.gateway.c2c.service.C2cAccessService;
import com.surprising.gateway.c2c.service.C2cAdService;
import com.surprising.gateway.c2c.service.C2cFundService;
import com.surprising.gateway.c2c.service.C2cOrderService;
import com.surprising.gateway.c2c.service.C2cPaymentAccountService;
import com.surprising.gateway.c2c.utils.C2cPaymentFormats;
import com.surprising.gateway.provider.auth.model.AuthModels.JwtPrincipal;
import com.surprising.gateway.provider.auth.service.TotpService;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.gateway.provider.product.GatewayProductServices;
import com.surprising.gateway.provider.support.Sha256Digests;
import com.surprising.product.api.ProductLine;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "INSTRUMENT_TEST_JDBC_URL", matches = ".+")
class C2cOrdersPostgresTest {
    private C2cDatabaseFixture db;
    private C2cAdsRepository adRows;
    private C2cOrdersRepository orderRows;
    private C2cFundsRepository intents;
    private C2cSubmissions requests;
    private C2cPaymentAccountService payments;
    private C2cAdService ads;
    private C2cOrderService orders;
    private C2cFundService funds;
    private C2cAccessService access;
    private AccountCommandGateway core;
    private UUID marketId, makerAccount, sellerAccount;
    private final ObjectMapper json = new ObjectMapper();

    private static JwtPrincipal user(long id) {
        return new JwtPrincipal(
                id, "qa_" + id, "NORMAL", List.of(), Instant.now().plusSeconds(600));
    }

    @BeforeEach
    void setup() throws Exception {
        db = new C2cDatabaseFixture();
        var jdbc = db.jdbc;
        jdbc.update("INSERT INTO gateway_users(user_id) VALUES(9),(11),(12),(13)");
        jdbc.update(
                "INSERT INTO assets(asset,scale_units,listed,trading_enabled)"
                        + " VALUES('USDT',100000000,true,true)");
        marketId = UUID.randomUUID();
        jdbc.update("UPDATE c2c_configuration SET enabled=true");
        jdbc.update(
                """
                INSERT INTO c2c_markets(market_id,asset,fiat,fiat_decimals,enabled,min_fiat,max_fiat,min_price,max_price,buyer_fee_ppm)
                VALUES(?,'USDT','CNY',2,true,1,100000,1,100,1000)
                """,
                marketId);
        jdbc.update(
                "UPDATE c2c_payment_methods SET enabled=true,currencies=ARRAY['CNY'] WHERE"
                        + " code='ALIPAY'");
        jdbc.update(
                "INSERT INTO c2c_merchants(user_id,status,application_text)"
                        + " VALUES(11,'APPROVED','QA')");
        db.seedMerchantBond(11);
        var properties = new GatewayProperties();
        properties
                .getSecurity()
                .setMfaSecretEncryptionKey("c2c-fixture-encryption-key-not-for-deployment");
        access = mock(C2cAccessService.class);
        payments =
                C2cDatabaseFixture.payments(jdbc, new TotpService(properties), json, null, access);
        makerAccount =
                payments.save(
                                11,
                                null,
                                0,
                                "CNY",
                                "ALIPAY",
                                C2cPaymentFormats.input(
                                        new C2cPaymentAccountInput.Details(
                                                "QA Seller", "qa-seller-account", "", null)))
                        .id();
        sellerAccount =
                payments.save(
                                12,
                                null,
                                0,
                                "CNY",
                                "ALIPAY",
                                C2cPaymentFormats.input(
                                        new C2cPaymentAccountInput.Details(
                                                "QA Taker", "qa-taker-account", "", null)))
                        .id();
        jdbc.update("UPDATE c2c_payment_accounts SET status='APPROVED'");
        var sqlClient = JdbcClient.create(jdbc);
        adRows = new C2cAdsRepository(sqlClient);
        orderRows = new C2cOrdersRepository(sqlClient);
        intents = new C2cFundsRepository(sqlClient);
        requests = new C2cSubmissions(sqlClient);
        var markets = C2cDatabaseFixture.markets(jdbc);
        ads = C2cDatabaseFixture.ads(jdbc, adRows, markets, payments, access, intents, requests);
        orders =
                C2cDatabaseFixture.orders(
                        jdbc, orderRows, adRows, markets, payments, access, intents, requests,
                        json);
        core = mock(AccountCommandGateway.class);
        var products = mock(GatewayProductServices.class);
        when(products.service(ProductLine.SPOT, AccountCommandGateway.class)).thenReturn(core);
        funds = new C2cFundService(intents, products, markets);
    }

    @AfterEach
    void cleanup() {
        if (db != null) db.close();
    }

    private C2cAd ad(String side) {
        var body =
                new C2cController.Publish(
                        marketId,
                        side,
                        "6.65",
                        "10",
                        "1",
                        "10000",
                        List.of("ALIPAY"),
                        side.equals("SELL") ? List.of(makerAccount) : List.of(),
                        900,
                        "Original terms",
                        0);
        String key = "qa-ad-" + UUID.randomUUID();
        requests.admit(11, key, "AD_PUBLISH", Sha256Digests.hex(json.writeValueAsString(body)));
        var value =
                db.transaction(() ->
                        ads.publish(
                                user(11),
                                "Bearer fixture",
                                key,
                                Sha256Digests.hex(json.writeValueAsString(body)),
                                C2cController.publishParameters(body),
                                "123456",
                                ""));
        settle();
        return adRows.get(value.id(), false);
    }

    private C2cQuote quote(C2cAd ad, long actor, String quantity) {
        return db.transaction(() ->
                orders.quote(
                        user(actor),
                        ad.id(),
                        "CRYPTO",
                        quantity,
                        ad.side().equals("SELL") ? makerAccount : sellerAccount));
    }

    private C2cOrder create(C2cQuote quote, long actor, String key) {
        requests.admit(actor, key, "ORDER_CREATE", Sha256Digests.hex(quote.id().toString()));
        return db.transaction(
                () -> orders.create(user(actor), "Bearer fixture", key, quote.id(), "123456", ""));
    }

    private C2cOrder create(C2cAd ad) {
        return create(quote(ad, 12, "2"), 12, "qa-order-" + UUID.randomUUID());
    }

    private void settle() {
        for (var id :
                db.jdbc.query(
                        "SELECT intent_id FROM c2c_fund_intents WHERE status NOT IN"
                                + " ('APPLIED','REJECTED') ORDER BY created_at",
                        (r, n) -> r.getObject(1, UUID.class))) funds.resume(id);
        for (var ad : adRows.progress(64))
            db.transaction(() -> {
                ads.finishFunding(ad.id());
                return null;
            });
        for (var id : orderRows.fundingReady(64))
            db.transaction(() -> {
                orders.finishFunding(id);
                return null;
            });
    }

    @Test
    void buyerPaidNeverReleasesMoneyAndSellerReleaseKeepsFeeAndNetEqualToGross() {
        var ad = ad("SELL");
        var order = create(ad);
        assertThat(order.status()).isEqualTo(C2cOrderStatus.PAYMENT_PENDING);
        db.transaction(() -> orders.paid(user(12), order.id(), null));
        assertThat(intents.find("ORDER", order.id(), "ORDER_RELEASE")).isNull();
        verify(core, times(1)).transferIn(any());
        db.jdbc.update(
                "UPDATE c2c_orders SET payment_expires_at=now()-interval '1 second' WHERE"
                        + " order_id=?",
                order.id());
        db.transaction(() -> {
            orders.expire(order.id());
            return null;
        });
        assertThat(orderRows.get(order.id(), false).status()).isEqualTo(C2cOrderStatus.PAID);
        db.transaction(() -> orders.release(user(11), "Bearer fixture", order.id(), "123456", ""));
        var net = intents.find("ORDER", order.id(), "ORDER_RELEASE");
        var fee = intents.find("ORDER", order.id(), "BUYER_FEE");
        assertThat(net.amountUnits() + fee.amountUnits()).isEqualTo(order.quantityUnits());
        assertThat(net.targetUserId()).isEqualTo(12);
        assertThat(fee.targetUserId()).isEqualTo(2);
        assertThat(orderRows.get(order.id(), false).status())
                .isEqualTo(C2cOrderStatus.RELEASE_PENDING);
        settle();
        assertThat(orderRows.get(order.id(), false).status()).isEqualTo(C2cOrderStatus.COMPLETED);
        assertThat(adRows.get(ad.id(), false).completedUnits()).isEqualTo(200000000);
        db.transaction(() -> orders.release(user(11), "Bearer fixture", order.id(), "", ""));
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM c2c_fund_intents", Integer.class))
                .isEqualTo(3);
    }

    @Test
    void unpaidCancellationRestoresAlreadyEscrowedSellAdInventoryWithoutASecondRefund() {
        var ad = ad("SELL");
        var order = create(ad);
        assertThatThrownBy(() ->
                        db.transaction(() -> orders.cancel(user(11), order.id(), "seller cancel")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() ->
                        db.transaction(
                                () -> orders.cancel(user(13), order.id(), "not a participant")))
                .isInstanceOf(IllegalStateException.class);
        db.transaction(() -> orders.cancel(user(12), order.id(), "changed payment plan"));
        assertThat(orderRows.get(order.id(), false).status()).isEqualTo(C2cOrderStatus.CANCELED);
        assertThat(adRows.get(ad.id(), false).availableUnits()).isEqualTo(1000000000);
        assertThat(intents.find("ORDER", order.id(), "ORDER_REFUND")).isNull();
        db.transaction(() -> orders.cancel(user(12), order.id(), "retry"));
        assertThat(adRows.get(ad.id(), false).availableUnits()).isEqualTo(1000000000);
    }

    @Test
    void buyAdOnlyStartsPaymentClockAfterSellerEscrowAndExpiryWaitsForRealRefundReceipt() {
        var ad = ad("BUY");
        var order = create(ad);
        assertThat(order.status()).isEqualTo(C2cOrderStatus.RESERVING);
        assertThat(order.paymentExpiresAt()).isNull();
        settle();
        order = orderRows.get(order.id(), false);
        final var id = order.id();
        assertThat(order.status()).isEqualTo(C2cOrderStatus.PAYMENT_PENDING);
        assertThat(order.paymentExpiresAt()).isAfter(Instant.now());
        db.jdbc.update(
                "UPDATE c2c_orders SET payment_expires_at=now()-interval '1 second' WHERE"
                        + " order_id=?",
                id);
        db.transaction(() -> {
            orders.expire(id);
            return null;
        });
        assertThat(orderRows.get(id, false).status()).isEqualTo(C2cOrderStatus.REFUND_PENDING);
        assertThat(adRows.get(ad.id(), false).availableUnits()).isEqualTo(800000000);
        settle();
        assertThat(orderRows.get(id, false).status()).isEqualTo(C2cOrderStatus.EXPIRED);
        assertThat(adRows.get(ad.id(), false).availableUnits()).isEqualTo(1000000000);
    }

    @Test
    void quoteCannotBeStolenOrUsedAfterPriceChangeAndOrderRetainsOldPaymentSnapshot() {
        var ad = ad("SELL");
        var quote = quote(ad, 12, "2");
        assertThatThrownBy(() -> create(quote, 13, "qa-stolen-order-key-001"))
                .isInstanceOf(IllegalStateException.class);
        var order = create(quote, 12, "qa-original-order-key-001");
        var oldSnapshot = order.paymentCiphertext();
        db.transaction(() ->
                payments.save(
                        11,
                        makerAccount,
                        payments.get(11, makerAccount, false).revision(),
                        "CNY",
                        "ALIPAY",
                        C2cPaymentFormats.input(
                                new C2cPaymentAccountInput.Details(
                                        "QA Seller", "qa-replacement-account", "", null))));
        assertThat(adRows.get(ad.id(), false).status()).isEqualTo("PAUSED");
        assertThat(orderRows.get(order.id(), false).paymentCiphertext()).isEqualTo(oldSnapshot);
        assertThat(payments.get(11, makerAccount, false).ciphertext()).isNotEqualTo(oldSnapshot);
        assertThat(orderRows.get(order.id(), false).terms()).isEqualTo("Original terms");
    }

    @Test
    void appealLocksSellerReleaseAndRefundDecisionCannotBeChangedAfterFundsIntentIsFixed() {
        var ad = ad("SELL");
        var order = create(ad);
        db.transaction(() -> orders.paid(user(12), order.id(), null));
        assertThatThrownBy(() -> db.transaction(() -> orders.cancel(user(12), order.id(), "paid")))
                .isInstanceOf(IllegalStateException.class);
        UUID appeal = db.transaction(() -> orders.appeal(user(12), order.id(), "payment dispute"));
        assertThatThrownBy(() ->
                        db.transaction(() ->
                                orders.release(
                                        user(11), "Bearer fixture", order.id(), "123456", "")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() ->
                        db.transaction(() -> {
                            orders.resolveAppeal(appeal, "REFUND", "self review", 12, 10);
                            return null;
                        }))
                .isInstanceOf(IllegalStateException.class);
        db.transaction(() -> {
            orders.resolveAppeal(appeal, "REFUND", "Evidence reviewed", 9, 100);
            return null;
        });
        assertThat(orderRows.get(order.id(), false).status())
                .isEqualTo(C2cOrderStatus.REFUND_PENDING);
        assertThatThrownBy(() ->
                        db.transaction(() -> {
                            orders.resolveAppeal(appeal, "RELEASE", "changed outcome", 9, 101);
                            return null;
                        }))
                .isInstanceOf(IllegalStateException.class);
        settle();
        assertThat(orderRows.get(order.id(), false).status()).isEqualTo(C2cOrderStatus.CANCELED);
        assertThat(adRows.get(ad.id(), false).closedUnits()).isEqualTo(200000000);
        assertThat(intents.find("ORDER", order.id(), "ORDER_RELEASE")).isNull();
    }

    @Test
    void concurrentBuyersCannotAllocateMoreThanTheHeldAdvertisementStock() throws Exception {
        var ad = ad("SELL");
        var q1 = quote(ad, 12, "7");
        var q2 = quote(ad, 13, "7");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var tasks = List.<Callable<Boolean>>of(() -> attempt(q1, 12), () -> attempt(q2, 13));
            var result = new ArrayList<Boolean>();
            for (var job : pool.invokeAll(tasks)) result.add(job.get());
            assertThat(result).containsExactlyInAnyOrder(true, false);
        }
        assertThat(adRows.get(ad.id(), false).reservedUnits()).isEqualTo(700000000);
        assertThat(db.jdbc.queryForObject("SELECT count(*) FROM c2c_orders", Integer.class))
                .isOne();
    }

    private boolean attempt(C2cQuote q, long id) {
        try {
            create(q, id, "qa-concurrent-order-" + id);
            return true;
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            return false;
        }
    }
}
