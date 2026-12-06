package com.surprising.derivatives.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.surprising.aeron.client.AeronClientPool;
import com.surprising.derivatives.lifecycle.model.LifecycleBusinessSettings;
import com.surprising.derivatives.lifecycle.model.LifecycleSettingsSnapshot;
import com.surprising.derivatives.lifecycle.service.LifecycleBusinessSettingsService;
import com.surprising.derivatives.lifecycle.task.DerivativesLifecycleMaintenanceTask;
import com.surprising.funding.provider.service.FundingService;
import com.surprising.instrument.api.cache.InstrumentSnapshotCache;
import com.surprising.instrument.provider.config.InstrumentSnapshotConfiguration;
import com.surprising.instrument.provider.service.InstrumentService;
import com.surprising.instrument.provider.service.InstrumentSnapshotSync;
import com.surprising.jpa.JpaSqlOperations;
import com.surprising.product.api.ProductLine;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

/** Production component scan, with only external I/O and background execution replaced. */
class LifecycleApplicationContextTest {
    @ParameterizedTest
    @EnumSource(
            value = ProductLine.class,
            names = {"SPOT"},
            mode = EnumSource.Mode.EXCLUDE)
    void mergedApplicationLoadsForEachDerivative(ProductLine line) {
        new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(
                        TestLifecycleAppConfig.class,
                        SurprisingDerivativesLifecycleApplication.class,
                        InstrumentSnapshotConfiguration.class,
                        InstrumentSnapshotSync.class)
                .withPropertyValues(
                        "spring.config.name=application",
                        "management.endpoint.health.group.readiness.include=readinessState",
                        "surprising.risk.product-line=" + line,
                        "surprising.liquidation.product-line=" + line,
                        "surprising.insurance.product-line=" + line,
                        "surprising.adl.product-line=" + line,
                        "surprising.price.consumer.product-line=" + line,
                        "surprising.funding.kafka.product-line=" + line,
                        "surprising.funding.calculation.enabled=false",
                        "surprising.funding.settlement.enabled=false",
                        "surprising.liquidation.execution.enabled=false",
                        "surprising.insurance.coverage.enabled=false",
                        "surprising.adl.scanner.enabled=false",
                        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
                .withBean(
                        AeronClientPool.class.getName(),
                        AeronClientPool.class,
                        () -> mock(AeronClientPool.class))
                .withBean(
                        InstrumentService.class.getName(),
                        InstrumentService.class,
                        () -> {
                            var instruments = mock(InstrumentService.class);
                            for (ProductLine p : ProductLine.values()) {
                                org.mockito.Mockito.when(instruments.snapshot(p))
                                        .thenReturn(
                                                new com.surprising.instrument.api.model
                                                        .InstrumentApiModels
                                                        .InstrumentSnapshotResponse(
                                                        p, 0, java.util.List.of()));
                            }
                            return instruments;
                        })
                .withBean(
                        DerivativesLifecycleMaintenanceTask.class.getName(),
                        DerivativesLifecycleMaintenanceTask.class,
                        () -> mock(DerivativesLifecycleMaintenanceTask.class))
                .with(runner ->
                        line.isFundingProduct()
                                ? runner.withBean(
                                        com.surprising.funding.provider.task.FundingMaintenanceTask
                                                .class
                                                .getName(),
                                        com.surprising.funding.provider.task.FundingMaintenanceTask
                                                .class,
                                        () ->
                                                mock(
                                                        com.surprising.funding.provider.task
                                                                .FundingMaintenanceTask.class))
                                : runner)
                .withBean(
                        "gatewaySharedJsonProducerFactory",
                        org.springframework.kafka.core.ProducerFactory.class,
                        () -> mock(org.springframework.kafka.core.ProducerFactory.class))
                .withBean(JpaSqlOperations.class, () -> mock(JpaSqlOperations.class))
                .withBean(
                        org.springframework.transaction.PlatformTransactionManager.class,
                        () ->
                                mock(
                                        org.springframework.transaction.PlatformTransactionManager
                                                .class))
                .withBean(
                        LifecycleBusinessSettingsService.class.getName(),
                        LifecycleBusinessSettingsService.class,
                        () -> {
                            var settings = mock(LifecycleBusinessSettingsService.class);
                            org.mockito.Mockito.when(settings.current())
                                    .thenReturn(
                                            new LifecycleSettingsSnapshot(
                                                    1,
                                                    LifecycleBusinessSettings.initial(),
                                                    "SYSTEM",
                                                    "composition fixture",
                                                    java.time.Instant.now()));
                            return settings;
                        })
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(
                        "disableBackgroundIo",
                        BeanPostProcessor.class,
                        () ->
                                new BeanPostProcessor() {
                                    @Override
                                    public Object postProcessBeforeInitialization(
                                            Object bean, String name) {
                                        if (bean
                                                instanceof
                                                AbstractKafkaListenerContainerFactory<?, ?, ?>
                                                        factory) factory.setAutoStartup(false);
                                        return bean;
                                    }
                                })
                .run(ctx -> {
                    assertThat(ctx)
                            .hasNotFailed()
                            .hasSingleBean(InstrumentSnapshotCache.class)
                            .hasSingleBean(AeronClientPool.class)
                            .hasSingleBean(InstrumentSnapshotSync.class)
                            .doesNotHaveBean("adlInstrumentSnapshotConsumer")
                            .doesNotHaveBean("adlInstrumentSnapshotConsumerFactory");
                    var shared = ctx.getBean(InstrumentSnapshotCache.class);
                    var row = mock(com.surprising.instrument.api.model.InstrumentResponse.class);
                    org.mockito.Mockito.when(row.instrumentId()).thenReturn(1);
                    org.mockito.Mockito.when(row.symbol()).thenReturn("BTC-USDT");
                    org.mockito.Mockito.when(row.contractType())
                            .thenReturn(
                                    java.util.Arrays.stream(
                                                    com.surprising.instrument.api.model
                                                            .InstrumentApiModels.ContractType
                                                            .values())
                                            .filter(type -> type.productLine() == line)
                                            .findFirst()
                                            .orElseThrow());
                    org.mockito.Mockito.when(row.changeId()).thenReturn(1L);
                    org.mockito.Mockito.when(row.lastChangeId()).thenReturn(2L);
                    org.mockito.Mockito.when(row.status())
                            .thenReturn(
                                    com.surprising.instrument.api.model.InstrumentApiModels
                                            .InstrumentStatus.HALT);
                    var event =
                            new com.surprising.instrument.api.model.InstrumentApiModels
                                    .InstrumentEvent(
                                    1,
                                    "BTC-USDT",
                                    2,
                                    com.surprising.instrument.api.model.InstrumentApiModels
                                            .InstrumentStatus.HALT,
                                    com.surprising.instrument.api.model.InstrumentApiModels
                                            .InstrumentEventType.STATUS_CHANGED,
                                    java.time.Instant.now(),
                                    com.surprising.instrument.api.model.InstrumentResponse
                                            .immutableCopy(row),
                                    line,
                                    2);
                    ctx.publishEvent(event);
                    assertThat(shared.current(line, 1).orElseThrow().status())
                            .isEqualTo(
                                    com.surprising.instrument.api.model.InstrumentApiModels
                                            .InstrumentStatus.HALT);
                    if (line.isFundingProduct())
                        assertThat(ctx).hasSingleBean(FundingService.class);
                    else assertThat(ctx).doesNotHaveBean(FundingService.class);
                    var mvc = MockMvcBuilders.webAppContextSetup(ctx).build();
                    mvc.perform(
                                    get("/api/v1/funding/admin/runtime-config")
                                            .header("X-Admin-User-Id", "merge-test"))
                            .andExpect(
                                    line.isFundingProduct()
                                            ? status().isOk()
                                            : status().isNotFound());
                });
    }

    @org.springframework.boot.autoconfigure.SpringBootApplication
    @org.springframework.context.annotation.ComponentScan(
            basePackages = {
                "com.surprising.derivatives.lifecycle",
                "com.surprising.price.consumer",
                "com.surprising.risk.provider",
                "com.surprising.liquidation.provider",
                "com.surprising.insurance.provider",
                "com.surprising.adl.provider"
            },
            nameGenerator =
                    org.springframework.context.annotation.FullyQualifiedAnnotationBeanNameGenerator
                            .class,
            excludeFilters =
                    @org.springframework.context.annotation.ComponentScan.Filter(
                            type = org.springframework.context.annotation.FilterType.REGEX,
                            pattern = "com\\.surprising\\.funding\\.provider\\..*"))
    @org.springframework.cloud.openfeign.EnableFeignClients(
            clients = com.surprising.instrument.api.client.InstrumentRpcApi.class)
    @org.springframework.scheduling.annotation.EnableScheduling
    @org.springframework.kafka.annotation.EnableKafka
    static class TestLifecycleAppConfig {}
}
