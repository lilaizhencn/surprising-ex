package com.surprising.gateway.provider.product;

import com.surprising.aeron.client.*;
import com.surprising.aeron.client.topology.AeronClusterTopologyProvider;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.ResponseStatus;
import com.surprising.gateway.provider.config.GatewayProductsProperties;
import com.surprising.gateway.provider.exception.GatewayExceptions.ProductUnavailableException;
import com.surprising.gateway.provider.model.GatewayModels.GatewayProductSetting;
import com.surprising.gateway.provider.service.GatewayProductSettings;
import com.surprising.instrument.api.model.InstrumentApiModels.InstrumentEvent;
import com.surprising.product.api.ProductLine;
import com.surprising.trading.api.utils.Guards;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.MapPropertySource;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 每条产品线拥有自己的连接、缓存、消费者和后台任务；共享父容器的认证、数据库及 WebSocket。 */
@Component
@DependsOn("instrumentService")
public final class GatewayProductServices implements AutoCloseable {
    private record Runtime(
            AnnotationConfigApplicationContext context, RequestMappingHandlerMapping mapping) {}

    private volatile Map<ProductLine, Runtime> products = Map.of();
    private volatile Map<ProductLine, String> errors = Map.of();
    private final GatewayProductsProperties configuration;
    private final GatewayProductSettings settings;
    private final ConfigurableApplicationContext parent;
    private final AeronClusterTopologyProvider topologyProvider;
    private volatile boolean closed;

    @Autowired
    public GatewayProductServices(
            ConfigurableApplicationContext parent,
            GatewayProductsProperties configuration,
            GatewayProductSettings settings,
            @Autowired(required = false) AeronClusterTopologyProvider topologyProvider,
            @Autowired(required = false) @Qualifier("productCommandMediaDriver")
                    io.aeron.driver.MediaDriver commandMediaDriver) {
        this.parent = parent;
        this.configuration = configuration;
        this.settings = settings;
        this.topologyProvider = topologyProvider;
    }

    public GatewayProductServices(
            ConfigurableApplicationContext parent,
            GatewayProductsProperties configuration,
            GatewayProductSettings settings,
            AeronClusterTopologyProvider topologyProvider) {
        this(parent, configuration, settings, topologyProvider, null);
    }

    public GatewayProductServices(
            ConfigurableApplicationContext parent,
            GatewayProductsProperties configuration,
            GatewayProductSettings settings) {
        this(parent, configuration, settings, null);
    }

    public synchronized void reload() {
        if (closed) return;
        var pending =
                settings.list().stream()
                        .filter(setting ->
                                setting.enabled() && !products.containsKey(setting.productLine()))
                        .map(setting -> setting.productLine())
                        .toList();
        var failures = new EnumMap<ProductLine, String>(ProductLine.class);
        if (!pending.isEmpty()) {
            var updated = new EnumMap<ProductLine, Runtime>(ProductLine.class);
            updated.putAll(products);
            try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var futures =
                        new java.util.LinkedHashMap<
                                ProductLine, java.util.concurrent.Future<Runtime>>();
                for (var product : pending) {
                    if (closed || Thread.currentThread().isInterrupted()) break;
                    futures.put(product, executor.submit(() -> start(product)));
                }
                for (var entry : futures.entrySet()) {
                    var product = entry.getKey();
                    try {
                        var runtime = entry.getValue().get();
                        if (closed) {
                            runtime.context().close();
                        } else {
                            updated.put(product, runtime);
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        failures.put(product, "初始化失败，请检查 Core 及本机服务日志；系统会自动重试");
                    } catch (java.util.concurrent.ExecutionException execution) {
                        failures.put(product, "初始化失败，请检查 Core 及本机服务日志；系统会自动重试");
                        org.slf4j.LoggerFactory.getLogger(getClass())
                                .warn(
                                        "product activation failed product={}",
                                        product,
                                        execution.getCause());
                    }
                }
            }
            if (!closed) {
                products = Collections.unmodifiableMap(updated); // 完整初始化后一次发布，不暴露半成品。
            }
        }
        errors = Collections.unmodifiableMap(failures);
    }

    private Runtime start(ProductLine product) {
        configuration.validate(product);
        var child = new AnnotationConfigApplicationContext();
        try {
            child.setId(parent.getId() + "/" + product.name());
            child.setParent(parent);
            child.getEnvironment().merge(parent.getEnvironment());
            child.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "gateway-product-" + product, productProperties(product)));
            org.springframework.boot.context.properties.source.ConfigurationPropertySources.attach(
                    child.getEnvironment());
            child.register(com.surprising.gateway.config.ProductBusinessConfiguration.class);
            if (product.isDerivative()) {
                child.register(
                        com.surprising.gateway.config.DerivativesBusinessConfiguration.class);
            }
            child.refresh();
            var mapping = new RequestMappingHandlerMapping();
            mapping.setApplicationContext(child);
            mapping.afterPropertiesSet();
            awaitCoreReadiness(child);
            awaitConsumerAssignments(child);
            requireActivationOpen(child);
            return new Runtime(child, mapping);
        } catch (RuntimeException | Error failure) {
            try {
                child.close();
            } catch (RuntimeException cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void awaitCoreReadiness(AnnotationConfigApplicationContext child) {
        var account =
                child.getBean(com.surprising.account.provider.service.AccountAeronGateway.class);
        long deadline =
                System.nanoTime() + SurprisingAeronClient.pooledConnectionTimeout().toNanos();
        RuntimeException connecting = null;
        while (true) {
            requireActivationOpen(child);
            if (connecting != null && System.nanoTime() - deadline >= 0) throw connecting;
            CoreResponse response;
            try {
                // Reuse this child's connecting pool. Ordinary request deadlines remain unchanged.
                response =
                        account.query(
                                CoreMessageType.LANE_METRICS_QUERY, UUID.randomUUID(), new byte[0]);
            } catch (RuntimeException failure) {
                requireActivationOpen(child);
                if (!isConnecting(failure) || System.nanoTime() - deadline >= 0) throw failure;
                connecting = failure;
                try {
                    TimeUnit.NANOSECONDS.sleep(
                            Math.min(
                                    TimeUnit.MILLISECONDS.toNanos(25),
                                    Math.max(1, deadline - System.nanoTime())));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Product activation interrupted", interrupted);
                }
                continue;
            }
            requireActivationOpen(child);
            Guards.rejectStateIf(
                    response.status() != ResponseStatus.OK,
                    () -> "Core readiness rejected: " + response.resultCode());
            return;
        }
    }

    private static boolean isConnecting(RuntimeException failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null)
            cause = cause.getCause();
        return cause instanceof CoreCommandOutcome.NotAcceptedException rejected
                && rejected.rejection().reason()
                        == CoreCommandOutcome.NotAcceptedReason.NOT_CONNECTED;
    }

    private void requireActivationOpen(AnnotationConfigApplicationContext child) {
        Guards.rejectStateIf(
                Thread.currentThread().isInterrupted(), "Product activation interrupted");
        Guards.rejectStateIf(closed || !child.isActive(), "Product activation stopped");
    }

    private void awaitConsumerAssignments(AnnotationConfigApplicationContext child) {
        requireActivationOpen(child);
        var listeners =
                child
                        .getBean(
                                org.springframework.kafka.config.KafkaListenerEndpointRegistry
                                        .class)
                        .getListenerContainers()
                        .stream()
                        .filter(
                                org.springframework.kafka.listener.MessageListenerContainer
                                        ::isAutoStartup)
                        .toList();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (listeners.stream()
                .anyMatch(listener ->
                        !listener.isRunning()
                                || Guards.isEmpty(listener.getAssignedPartitions()))) {
            requireActivationOpen(child);
            Guards.rejectStateIf(System.nanoTime() >= deadline, "Kafka consumers are not assigned");
            try {
                java.util.concurrent.TimeUnit.MILLISECONDS.sleep(25);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Product activation interrupted", ex);
            }
        }
    }

    public List<ProductLine> enabled() {
        return List.copyOf(products.keySet());
    }

    public Map<ProductLine, String> errors() {
        return errors;
    }

    /** 只有数据库明确未启用的产品可按零资产展示；连接失败与初始化中不能归为零。 */
    public List<ProductLine> disabled() {
        return settings.list().stream()
                .filter(setting -> !setting.enabled())
                .map(GatewayProductSetting::productLine)
                .toList();
    }

    public void requireEnabled(ProductLine product) {
        if (product == null || !products.containsKey(product))
            throw new ProductUnavailableException(product);
    }

    public <T> T service(ProductLine product, Class<T> type) {
        requireEnabled(product);
        return products.get(product).context().getBean(type);
    }

    public RequestMappingHandlerMapping internalMapping(ProductLine product) {
        requireEnabled(product);
        return products.get(product).mapping();
    }

    Map<String, Object> productProperties(ProductLine product) {
        var core = configuration.coreFor(product);
        Map<String, Object> values = new HashMap<>();
        for (String prefix :
                List.of(
                        "surprising.account.kafka",
                        "surprising.trading.order.kafka",
                        "surprising.trading.trigger",
                        "surprising.price.consumer",
                        "surprising.websocket.kafka",
                        "surprising.price.index.kafka",
                        "surprising.price.mark.kafka",
                        "surprising.candlestick.kafka",
                        "surprising.risk",
                        "surprising.insurance",
                        "surprising.funding.kafka"))
            values.put(prefix + ".product-line", product.name());
        List<String> hosts =
                (topologyProvider != null)
                        ? topologyProvider.lookupHostnames(product)
                        : core.getHostnames();
        if (Guards.isEmpty(hosts)) {
            hosts = core.getHostnames();
        }
        String joinedHosts = String.join(",", hosts);
        for (String prefix :
                List.of(
                        "surprising.account.aeron",
                        "surprising.trading.order.aeron",
                        "surprising.trading.trigger.aeron",
                        "surprising.risk.aeron")) {
            values.put(prefix + ".hostnames", joinedHosts);
            values.put(prefix + ".egress-hostname", core.getEgressHostname());
            values.put(prefix + ".response-timeout", core.getResponseTimeout().toMillis() + "ms");
            values.put(
                    prefix + ".client-connections",
                    "surprising.trading.trigger.aeron".equals(prefix)
                            ? 1
                            : core.getClientConnections());
        }
        values.put("surprising.price.mark.aeron.hostnames", joinedHosts);
        values.put("surprising.price.mark.aeron.egress-hostname", core.getEgressHostname());
        values.put(
                "surprising.price.mark.aeron.response-timeout",
                core.getResponseTimeout().toMillis() + "ms");
        var env = parent != null ? parent.getEnvironment() : null;
        String baseStateDir =
                env != null
                        ? env.getProperty(
                                "surprising.candlestick.stream.state-dir", "data/kafka-streams")
                        : "data/kafka-streams";
        values.put(
                "surprising.candlestick.stream.state-dir",
                Path.of(baseStateDir, product.name().toLowerCase(Locale.ROOT)).toString());
        String baseMarketChannel =
                env != null
                        ? env.getProperty(
                                "surprising.price.mark.market-channel",
                                "aeron:udp?endpoint=127.0.0.1:21407")
                        : "aeron:udp?endpoint=127.0.0.1:21407";
        values.put(
                "surprising.price.mark.market-channel",
                perProductChannel(baseMarketChannel, product));
        return values;
    }

    private static String perProductChannel(String baseChannel, ProductLine product) {
        if (Guards.isBlank(baseChannel)) return baseChannel;
        int colon = baseChannel.lastIndexOf(':');
        if (colon < 0 || colon == baseChannel.length() - 1) return baseChannel;
        try {
            int port = Integer.parseInt(baseChannel.substring(colon + 1).trim());
            return baseChannel.substring(0, colon + 1) + (port + product.ordinal());
        } catch (NumberFormatException ignored) {
            return baseChannel;
        }
    }

    @EventListener
    public void onInstrumentEvent(InstrumentEvent event) {
        if (closed || event == null || event.productLine() == null) return;
        Runtime runtime = products.get(event.productLine());
        if (runtime != null && runtime.context().isActive()) {
            runtime.context().publishEvent(event);
        }
    }

    @Override
    @PreDestroy
    public void close() {
        closed = true;
        synchronized (this) {
            var contexts = new ArrayList<>(products.values());
            Collections.reverse(contexts);
            RuntimeException failure = null;
            for (var child : contexts) {
                try {
                    child.context().close();
                } catch (RuntimeException ex) {
                    if (failure == null) failure = ex;
                    else if (failure != ex) failure.addSuppressed(ex);
                }
            }
            products = Map.of();
            errors = Map.of();
            if (failure != null) throw failure;
        }
    }
}
