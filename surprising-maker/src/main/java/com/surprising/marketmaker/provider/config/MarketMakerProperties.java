package com.surprising.marketmaker.provider.config;

import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.model.TradingApiModels.MarginMode;
import com.surprising.trading.api.utils.Guards;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.validation.annotation.Validated;

@Getter
@Validated
public class MarketMakerProperties {
    private volatile MarketMakerBusinessSettings businessSettings;

    public Engine getEngine() {
        return businessSettings == null ? engine : businessSettings.engine();
    }

    public Quoting getQuoting() {
        return businessSettings == null ? quoting : businessSettings.quoting();
    }

    public Risk getRisk() {
        return businessSettings == null ? risk : businessSettings.risk();
    }

    public Trade getTrade() {
        return businessSettings == null ? trade : businessSettings.trade();
    }

    public ReferenceMarket getReferenceMarket() {
        return businessSettings == null ? referenceMarket : businessSettings.referenceMarket();
    }

    public void install(MarketMakerBusinessSettings settings) {
        Guards.rejectIf(
                settings == null
                        || settings.engine() == null
                        || settings.quoting() == null
                        || settings.risk() == null
                        || settings.trade() == null
                        || settings.referenceMarket() == null,
                "complete maker business settings are required");
        settings.engine().setNodeId(getEngine().getNodeId());
        businessSettings = settings;
    }

    @Setter @jakarta.validation.constraints.NotNull private ProductLine productLine;
    private java.util.Set<ProductLine> productLines = new java.util.LinkedHashSet<>();
    @Setter @Valid private Engine engine = new Engine();

    public void setProductLines(java.util.Collection<ProductLine> lines) {
        var next = new java.util.LinkedHashSet<ProductLine>();
        if (lines != null) {
            for (ProductLine line : lines) {
                if (line != null) {
                    next.add(line);
                }
            }
        }
        this.productLines = next;
        if (this.productLine == null && !next.isEmpty()) {
            this.productLine = next.iterator().next();
        }
    }

    public java.util.Set<ProductLine> configuredProductLines() {
        var lines = new java.util.LinkedHashSet<ProductLine>();
        if (productLine != null) {
            lines.add(productLine);
        }
        if (productLines != null) {
            lines.addAll(productLines);
        }
        for (Strategy strategy : strategies) {
            if (strategy != null && strategy.getProductLine() != null) {
                lines.add(strategy.getProductLine());
            }
        }
        for (ReferenceMarket.Source source : getReferenceMarket().getSources()) {
            if (source != null && source.isEnabled() && source.getProductLine() != null) {
                lines.add(source.getProductLine());
            }
        }
        return java.util.Collections.unmodifiableSet(lines);
    }
    @Setter @Valid private Quoting quoting = new Quoting();
    @Setter @Valid private Risk risk = new Risk();

    /** 启动时校验所有启用的行情源和策略配置。 */
    public void validateBusinessSettings() {
        var engine = getEngine();
        var referenceMarket = getReferenceMarket();
        if (engine.quoteWatchdogInterval == null
                || engine.minQuoteInterval == null
                || engine.tradeInterval == null
                || (engine.quoteWatchdogInterval.isNegative()
                        || engine.quoteWatchdogInterval.toMillis() < 100)
                || engine.minQuoteInterval.isNegative()
                || engine.tradeInterval.isNegative())
            throw new IllegalArgumentException(
                    "maker minQuoteInterval/tradeInterval must be non-negative and quote watchdog"
                            + " at least 100ms");
        var identities = new java.util.HashSet<String>();
        for (Strategy strategy : strategies) {
            Guards.rejectIf(
                    !identities.add(
                            strategy.getProductLine()
                                    + ":"
                                    + strategy.getStrategyId().toLowerCase(java.util.Locale.ROOT)),
                    "duplicate maker strategy ID");
        }
    }

    @Setter @Valid private Trade trade = new Trade();
    @Valid private ReferenceMarket referenceMarket = new ReferenceMarket();
    @Setter @Valid private List<Strategy> strategies = new ArrayList<>();

    public void setReferenceMarket(ReferenceMarket referenceMarket) {
        this.referenceMarket = referenceMarket == null ? new ReferenceMarket() : referenceMarket;
    }

    @Getter
    @Setter
    public static class Engine {
        private boolean enabled;
        @com.fasterxml.jackson.annotation.JsonIgnore private String nodeId;

        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration quoteWatchdogInterval = Duration.ofSeconds(1);

        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration minQuoteInterval = Duration.ofMillis(250);

        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration tradeInterval = Duration.ZERO;
    }

    @Getter
    @Setter
    public static class Quoting {
        @Min(1)
        @Max(200)
        private int orderBookDepth = 20;

        @Min(1)
        @Max(50)
        private int orderLevels = 3;

        @Positive private long minSpreadTicks = 10L;
        @Positive private long levelSpacingTicks = 10L;
        @PositiveOrZero private long refreshThresholdTicks = 2L;

        /** PMM relative refresh tolerance; combines with the minimum tick threshold. */
        @Min(0)
        @Max(100_000)
        private long refreshTolerancePpm = 0L;

        /** Permitted size drift before a resting quote is canceled and replaced. */
        @Min(0)
        @Max(900_000)
        private long quantityRefreshTolerancePpm = 0L;

        /**
         * Stable per-level size variation, blended with the external depth. Zero keeps direct
         * sizing.
         */
        @Min(0)
        @Max(900_000)
        private long quantityVariationPpm = 0L;

        /** PMM minimum distance from the external reference on each side. */
        @Min(0)
        @Max(100_000)
        private long halfSpreadPpm = 0L;

        /**
         * Conservative linear maker fee when the account fee policy exceeds the instrument default.
         */
        @Min(0)
        @Max(999_999)
        private long makerFeeReservePpm;

        @Min(0)
        @Max(100_000)
        private long minNetHalfSpreadPpm;

        /** Maximum pressure/inventory quote skew; zero disables. Tick rounding bounds apply. */
        @Min(0)
        @Max(1000)
        private long referencePressureSkewPpm;

        @Min(0)
        @Max(1000)
        private long inventoryPriceSkewPpm;

        /** Quote-asset units; zero disables the deployment-specific depth target. */
        @PositiveOrZero private long linearLiquidityTargetNotionalUnits;

        @Min(1)
        @Max(100_000)
        private long liquiditySlippagePpm = 100;

        @Min(2)
        @Max(1000)
        private int maxOpenOrdersPerAccountSymbol = 30;

        @Min(1)
        @Max(100000)
        private long maxPriceDeviationPpm = 5000L;

        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration orderReconciliationInterval = Duration.ofMillis(500);

        @Min(0)
        @Max(5_000_000)
        private long volatilitySpreadMultiplierPpm = 500_000L;

        @Positive private long maxVolatilitySpreadTicks = 100L;

        /**
         * Maximum non-crossing quote updates per cycle; 0 updates all drifted levels in one pass.
         */
        @Min(0)
        @Max(100)
        private int maxQuoteUpdatesPerCycle = 0;

        /** Amend drifted same-level quotes atomically in place instead of cancel + re-place. */
        private boolean preferInPlaceAmend = false;
    }

    @Getter
    @Setter
    public static class Risk {
        @Positive private long maxInventorySteps = 10_000L;

        @Min(0)
        @Max(1_000_000)
        private long maxInventorySkewPpm = 800_000L;
    }

    @Getter
    @Setter
    public static class Trade {
        /** Normal core batch size for simulated users; not a per-cycle operation quota. */
        @Min(1)
        @Max(20)
        private int ordersPerBatch = 1;

        private boolean enabled;

        @Size(max = 50)
        private List<@Positive Long> accountIds = new ArrayList<>();

        @Positive private long minQuantitySteps = 1L;
        @Positive private long maxQuantitySteps = 10L;
        @PositiveOrZero private long slippageTicks = 5L;

        @Min(1)
        @Max(20)
        private int maxSweepLevels = 1;

        @PositiveOrZero private long inventoryThresholdSteps = 5_000L;

        public void setAccountIds(List<Long> accountIds) {
            this.accountIds = accountIds == null ? new ArrayList<>() : new ArrayList<>(accountIds);
        }
    }

    @Getter
    public static class ReferenceMarket {
        @Setter private boolean enabled = true;
        @Setter private boolean webSocketEnabled = true;

        @Setter
        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration refreshInterval = Duration.ofMillis(500);

        @Setter
        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration maxAge = Duration.ofSeconds(3);

        @Setter
        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration requestTimeout = Duration.ofSeconds(2);

        @Setter
        @com.fasterxml.jackson.annotation.JsonFormat(
                shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
        private Duration reconnectBackoff = Duration.ofSeconds(5);

        @Setter
        @Min(1)
        @Max(100)
        private int depthLevels = 20;

        @Setter
        @Min(1)
        @Max(1_000_000)
        private long quantityScalePpm = 1_000_000L;

        @Setter @Positive private long minQuantitySteps = 1L;
        @Setter @Positive private long maxQuantitySteps = 1_000L;

        @Size(max = 1000)
        @Valid
        private List<Source> sources = new ArrayList<>();

        public void setSources(List<Source> sources) {
            this.sources = sources == null ? new ArrayList<>() : new ArrayList<>(sources);
        }

        @Getter
        public static class Source {
            @Setter private boolean enabled = true;

            /** External contracts converted into our base-asset quantity; 1_000_000 means 1:1. */
            @Setter
            @Min(1)
            @Max(1_000_000)
            private long quantityScalePpm = 1_000_000L;

            private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;

            @Setter
            @NotBlank
            @Size(max = 64)
            private String name;

            @Setter
            @NotBlank
            @Size(max = 64)
            private String instrumentId;

            @Setter
            @NotBlank
            @Size(max = 64)
            private String externalSymbol;

            @Setter
            @NotBlank
            @Size(max = 2048)
            private String url;

            @Setter
            @NotBlank
            @Size(max = 64)
            private String parser;

            @Setter
            @Size(max = 2048)
            private String webSocketUrl;

            @Setter
            @Size(max = 2048)
            private String webSocketSubscribeMessage;

            @Setter
            @Size(max = 64)
            private String webSocketParser;

            public void setProductLine(ProductLine productLine) {
                this.productLine = productLine == null ? ProductLine.LINEAR_PERPETUAL : productLine;
            }
        }
    }

    @Getter
    @Setter
    public static class Strategy {
        @NotBlank
        @Size(max = 64)
        private String strategyId;

        private ProductLine productLine = ProductLine.LINEAR_PERPETUAL;
        private boolean enabled;

        @Size(min = 1)
        private List<@Positive Long> accountIds = new ArrayList<>();

        @Size(min = 1)
        private List<@NotBlank @Size(max = 64) String> instrumentIds = new ArrayList<>();

        @Positive private long baseQuantitySteps = 1L;

        /** 没有盘口、外部参考行情时使用的显式启动锚点。默认关闭，生产环境必须依赖实时行情； 仅测试或刚上架且已由运营确认价格的策略可以显式配置。 */
        @PositiveOrZero private long initialAnchorPriceTicks;

        private MarginMode marginMode = MarginMode.CROSS;
        @PositiveOrZero private long spreadTicks;
        @PositiveOrZero private long levelSpacingTicks;
        @PositiveOrZero private Long maxInventorySteps;
        @PositiveOrZero private Long maxInventorySkewPpm;

        @Min(0)
        @Max(50)
        private Integer orderLevels;

        public void setProductLine(ProductLine productLine) {
            this.productLine = productLine == null ? ProductLine.LINEAR_PERPETUAL : productLine;
        }

        public MarginMode getMarginMode() {
            return MarginMode.defaultIfNull(marginMode);
        }

        public void setMarginMode(MarginMode marginMode) {
            this.marginMode = MarginMode.defaultIfNull(marginMode);
        }
    }
}
