package com.surprising.instrument.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.instrument.provider.repository.InstrumentIndexSourceRepository;
import com.surprising.instrument.provider.repository.InstrumentRepository;
import com.surprising.instrument.provider.repository.InstrumentRiskBracketRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InstrumentStorageServiceTest {

    private final InstrumentRepository instrumentRepository = mock(InstrumentRepository.class);
    private final InstrumentRiskBracketRepository riskBracketRepository =
            mock(InstrumentRiskBracketRepository.class);
    private final InstrumentIndexSourceRepository indexSourceRepository =
            mock(InstrumentIndexSourceRepository.class);
    private final InstrumentStorageService storageService =
            new InstrumentStorageService(
                    instrumentRepository,
                    mock(
                            com.surprising.instrument.provider.repository
                                    .InstrumentChangeLogRepository.class),
                    riskBracketRepository,
                    indexSourceRepository,
                    null,
                    tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build());

    @Test
    void unchangedVersionDoesNotReadFullConfiguration() {
        var line = com.surprising.product.api.ProductLine.SPOT;
        when(instrumentRepository.snapshotVersion(line)).thenReturn("v1");
        assertThat(storageService.configuration(line, "v1")).isNull();
        org.mockito.Mockito.verifyNoInteractions(riskBracketRepository, indexSourceRepository);
        org.mockito.Mockito.verify(instrumentRepository, org.mockito.Mockito.never())
                .list(
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.any());
    }

    @Test
    void latestAggregatesSingleTableRepositories() {
        InstrumentResponse core = mock(InstrumentResponse.class);
        var key =
                new com.surprising.instrument.provider.repository.InstrumentKey(
                        com.surprising.product.api.ProductLine.LINEAR_PERPETUAL, 1);
        RiskLimitBracket bracket = mock(RiskLimitBracket.class);
        IndexSourceConfig source = mock(IndexSourceConfig.class);
        when(core.symbol()).thenReturn("BTC-USDT");
        org.mockito.Mockito.when(core.instrumentId()).thenReturn(1);
        when(core.changeId()).thenReturn(3L);
        when(core.contractType())
                .thenReturn(
                        com.surprising.instrument.api.model.InstrumentApiModels.ContractType
                                .LINEAR_PERPETUAL);
        when(instrumentRepository.current(
                        1, com.surprising.product.api.ProductLine.LINEAR_PERPETUAL))
                .thenReturn(Optional.of(core));
        when(riskBracketRepository.findAll(List.of(key))).thenReturn(Map.of(key, List.of(bracket)));
        when(indexSourceRepository.findAll(List.of(key))).thenReturn(Map.of(key, List.of(source)));

        InstrumentResponse response =
                storageService
                        .latest(1, com.surprising.product.api.ProductLine.LINEAR_PERPETUAL)
                        .orElseThrow();

        assertThat(response.symbol()).isEqualTo("BTC-USDT");
        assertThat(response.changeId()).isEqualTo(3L);
        assertThat(response.riskLimitBrackets()).containsExactly(bracket);
        assertThat(response.indexSources()).containsExactly(source);
    }
}
