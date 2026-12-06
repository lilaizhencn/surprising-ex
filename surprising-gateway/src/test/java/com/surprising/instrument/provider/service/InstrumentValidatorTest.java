package com.surprising.instrument.provider.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentUpsertRequest;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class InstrumentValidatorTest {

    private final InstrumentValidator validator = new InstrumentValidator();

    @Test
    void rejectsSpotTickerForOptionRiskInputs() {
        var json = new tools.jackson.databind.ObjectMapper();
        var fields = (tools.jackson.databind.node.ObjectNode) json.valueToTree(optionRequest());
        ((tools.jackson.databind.node.ObjectNode) fields.path("indexSources").get(0))
                .put("parser", "BINANCE_BOOK_TICKER");
        assertThatThrownBy(() ->
                        validator.validate(json.treeToValue(fields, InstrumentUpsertRequest.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OPTION_RISK_TICKER");
    }

    @Test
    void rejectsTooFewEnabledIndexSources() {
        InstrumentUpsertRequest request =
                request(List.of(source("A", true), source("B", false)), 2);

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enabled index sources");
    }

    @Test
    void acceptsSpotInstrumentWithoutPerpetualRiskAndIndexSources() {
        InstrumentUpsertRequest request = spotRequest();

        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void validatesOptionalSpotIndexSources() {
        var json = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
        var fields = (tools.jackson.databind.node.ObjectNode) json.valueToTree(spotRequest());
        fields.set("indexSources", json.valueToTree(List.of(source("A", true))));
        assertThatCode(() ->
                        validator.validate(json.treeToValue(fields, InstrumentUpsertRequest.class)))
                .doesNotThrowAnyException();
        fields.put("minValidIndexSources", 2);
        assertThatThrownBy(() ->
                        validator.validate(json.treeToValue(fields, InstrumentUpsertRequest.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("enabled index sources");
    }

    @Test
    void rejectsOptionStrikeNotAlignedWithPriceTickBeforePersisting() {
        var json = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build();
        var fields = (tools.jackson.databind.node.ObjectNode) json.valueToTree(optionRequest());
        fields.put("priceTickUnits", 100);
        fields.put("strikePriceUnits", 50_000_000_001L);
        assertThatThrownBy(() ->
                        validator.validate(json.treeToValue(fields, InstrumentUpsertRequest.class)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strikePriceUnits must align");
    }

    @Test
    void rejectsSpotInstrumentWithPerpetualContractType() {
        InstrumentUpsertRequest request =
                new InstrumentUpsertRequest(
                        null,
                        "BTC-USDT-SPOT",
                        InstrumentType.SPOT,
                        ContractType.LINEAR_PERPETUAL,
                        3,
                        1,
                        1,
                        1_000_000L,
                        1,
                        10_000_000L,
                        100_000L,
                        1L,
                        100_000L,
                        500_000_000L,
                        1_000_000_000_000_000L,
                        10_000L,
                        1,
                        3,
                        List.of("LIMIT"),
                        List.of("GTC", "IOC"),
                        true,
                        false,
                        false,
                        1_000_000L,
                        1_000_000L,
                        1L,
                        200L,
                        500L,
                        1L,
                        0L,
                        1L,
                        1,
                        0L,
                        0L,
                        0L,
                        1L,
                        1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        InstrumentStatus.TRADING,
                        null,
                        List.of(),
                        List.of());

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SPOT instruments must use SPOT contractType");
    }

    @Test
    void rejectsSpotInstrumentWithReduceOnlyEnabled() {
        InstrumentUpsertRequest request =
                new InstrumentUpsertRequest(
                        null,
                        "BTC-USDT-SPOT",
                        InstrumentType.SPOT,
                        ContractType.SPOT,
                        3,
                        1,
                        1,
                        1_000_000L,
                        1,
                        10_000_000L,
                        100_000L,
                        1L,
                        100_000L,
                        500_000_000L,
                        1_000_000_000_000_000L,
                        10_000L,
                        1,
                        3,
                        List.of("LIMIT"),
                        List.of("GTC", "IOC"),
                        true,
                        true,
                        false,
                        1_000_000L,
                        1_000_000L,
                        1L,
                        200L,
                        500L,
                        1L,
                        0L,
                        1L,
                        0,
                        0L,
                        0L,
                        0L,
                        1L,
                        1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        InstrumentStatus.TRADING,
                        null,
                        List.of(),
                        List.of());

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("spot instruments cannot enable reduce-only");
    }

    @Test
    void acceptsDeliveryInstrumentWithExpiryMetadata() {
        InstrumentUpsertRequest request = deliveryRequest();

        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void acceptsOptionInstrumentWithOptionMetadata() {
        InstrumentUpsertRequest request = optionRequest();

        assertThatCode(() -> validator.validate(request)).doesNotThrowAnyException();
    }

    @Test
    void rejectsDeliveryInstrumentWithPerpetualContractType() {
        InstrumentUpsertRequest request =
                expiringDerivativeRequest(
                        "BTC-USDT-260327",
                        InstrumentType.DELIVERY,
                        ContractType.LINEAR_PERPETUAL,
                        null,
                        null,
                        null,
                        null,
                        null,
                        ContractSettlementMethod.CASH);

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DELIVERY instruments must use a delivery contractType");
    }

    @Test
    void rejectsDeliveryInstrumentWithoutExpiryTime() {
        InstrumentUpsertRequest request =
                expiringDerivativeRequest(
                        "BTC-USDT-260327",
                        InstrumentType.DELIVERY,
                        ContractType.LINEAR_DELIVERY,
                        null,
                        expiry().plusSeconds(300),
                        null,
                        null,
                        null,
                        ContractSettlementMethod.CASH);

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DELIVERY instruments require expiryTime");
    }

    @Test
    void rejectsOptionInstrumentWithoutStrikePrice() {
        InstrumentUpsertRequest request =
                expiringDerivativeRequest(
                        "BTC-USDT-260327-50000-C",
                        InstrumentType.OPTION,
                        ContractType.VANILLA_OPTION,
                        expiry(),
                        expiry().plusSeconds(300),
                        "1",
                        null,
                        OptionType.CALL,
                        ContractSettlementMethod.CASH);

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strikePriceUnits must be positive");
    }

    @Test
    void rejectsNonPerpetualFundingSettings() {
        InstrumentUpsertRequest request =
                new InstrumentUpsertRequest(
                        null,
                        "BTC-USDT-SPOT",
                        InstrumentType.SPOT,
                        ContractType.SPOT,
                        3,
                        1,
                        1,
                        1_000_000L,
                        1,
                        10_000_000L,
                        100_000L,
                        1L,
                        100_000L,
                        500_000_000L,
                        1_000_000_000_000_000L,
                        10_000L,
                        1,
                        3,
                        List.of("LIMIT"),
                        List.of("GTC", "IOC"),
                        true,
                        false,
                        false,
                        1_000_000L,
                        1_000_000L,
                        1L,
                        200L,
                        500L,
                        1L,
                        0L,
                        1L,
                        8,
                        100L,
                        0L,
                        0L,
                        1L,
                        1,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        InstrumentStatus.TRADING,
                        null,
                        List.of(),
                        List.of());

        assertThatThrownBy(() -> validator.validate(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("non-perpetual instruments must not define funding settings");
    }

    private InstrumentUpsertRequest request(List<IndexSourceConfig> sources, int minValidSources) {
        return new InstrumentUpsertRequest(
                null,
                "BTC-USDT",
                InstrumentType.PERPETUAL,
                ContractType.LINEAR_PERPETUAL,
                3,
                1,
                1,
                1_000_000L,
                1,
                10_000_000L,
                100_000L,
                1L,
                100_000L,
                500_000_000L,
                1_000_000_000_000_000L,
                10_000L,
                1,
                3,
                List.of("LIMIT", "MARKET"),
                List.of("GTC", "IOC"),
                true,
                true,
                true,
                100_000_000L,
                10_000L,
                5_000L,
                200L,
                500L,
                500_000_000_000_000L,
                300_000L,
                25_000_000_000_000L,
                8,
                100L,
                3_000L,
                -3_000L,
                1_000_000_000_000L,
                minValidSources,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                InstrumentStatus.TRADING,
                null,
                List.of(
                        new RiskLimitBracket(
                                1, 0L, 500_000_000_000_000L, 100_000_000L, 10_000L, 5_000L)),
                sources);
    }

    private InstrumentUpsertRequest spotRequest() {
        return new InstrumentUpsertRequest(
                null,
                "BTC-USDT-SPOT",
                InstrumentType.SPOT,
                ContractType.SPOT,
                3,
                1,
                1,
                1_000_000L,
                1,
                10_000_000L,
                100_000L,
                1L,
                100_000L,
                500_000_000L,
                1_000_000_000_000_000L,
                10_000L,
                1,
                3,
                List.of("LIMIT"),
                List.of("GTC", "IOC"),
                true,
                false,
                false,
                1_000_000L,
                1_000_000L,
                1L,
                200L,
                500L,
                1L,
                0L,
                1L,
                0,
                0L,
                0L,
                0L,
                1L,
                1,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                InstrumentStatus.TRADING,
                null,
                List.of(),
                List.of());
    }

    private InstrumentUpsertRequest deliveryRequest() {
        return expiringDerivativeRequest(
                "BTC-USDT-260327",
                InstrumentType.DELIVERY,
                ContractType.LINEAR_DELIVERY,
                expiry(),
                expiry().plusSeconds(300),
                null,
                null,
                null,
                ContractSettlementMethod.CASH);
    }

    private InstrumentUpsertRequest optionRequest() {
        return expiringDerivativeRequest(
                "BTC-USDT-260327-50000-C",
                InstrumentType.OPTION,
                ContractType.VANILLA_OPTION,
                expiry(),
                expiry().plusSeconds(300),
                "1",
                50_000_000_000L,
                OptionType.CALL,
                ContractSettlementMethod.CASH);
    }

    private InstrumentUpsertRequest expiringDerivativeRequest(
            String symbol,
            InstrumentType instrumentType,
            ContractType contractType,
            Instant expiryTime,
            Instant deliveryTime,
            String underlyingInstrumentId,
            Long strikePriceUnits,
            OptionType optionType,
            ContractSettlementMethod settlementMethod) {
        return new InstrumentUpsertRequest(
                null,
                symbol,
                instrumentType,
                contractType,
                3,
                1,
                1,
                1_000_000L,
                1,
                10_000_000L,
                100_000L,
                1L,
                100_000L,
                500_000_000L,
                1_000_000_000_000_000L,
                10_000L,
                1,
                3,
                List.of("LIMIT", "MARKET"),
                List.of("GTC", "IOC"),
                true,
                true,
                true,
                100_000_000L,
                10_000L,
                5_000L,
                200L,
                500L,
                500_000_000_000_000L,
                300_000L,
                25_000_000_000_000L,
                0,
                0L,
                0L,
                0L,
                1_000_000_000_000L,
                2,
                expiryTime,
                deliveryTime,
                underlyingInstrumentId,
                underlyingInstrumentId == null ? null : com.surprising.product.api.ProductLine.SPOT,
                strikePriceUnits,
                optionType,
                optionType == null ? null : OptionExerciseStyle.EUROPEAN,
                settlementMethod,
                InstrumentStatus.PRE_TRADING,
                null,
                List.of(
                        new RiskLimitBracket(
                                1, 0L, 500_000_000_000_000L, 100_000_000L, 10_000L, 5_000L)),
                List.of(
                        source("A", true, contractType.isOption()),
                        source("B", true, contractType.isOption())));
    }

    private Instant expiry() {
        return Instant.parse("2026-03-27T08:00:00Z");
    }

    private IndexSourceConfig source(String name, boolean enabled) {
        return source(name, enabled, false);
    }

    private IndexSourceConfig source(String name, boolean enabled, boolean option) {
        String parser = option ? "OPTION_RISK_TICKER" : "BINANCE_BOOK_TICKER";
        return new IndexSourceConfig(
                name,
                enabled,
                "https://example.com",
                "/ticker",
                "BTCUSDT",
                parser,
                "USDT",
                "USDT",
                null,
                null,
                null,
                "DISCOUNT",
                "MULTIPLY",
                500_000L,
                true,
                "wss://example.com",
                "{}",
                parser,
                1_000_000L);
    }
}
