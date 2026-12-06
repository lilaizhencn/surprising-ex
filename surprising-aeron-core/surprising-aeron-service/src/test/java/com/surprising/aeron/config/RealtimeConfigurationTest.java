package com.surprising.aeron.config;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RealtimeConfigurationTest {
    private RealtimeConfiguration bind(Map<String, Object> properties) {
        Map<String, String> str = new java.util.LinkedHashMap<>();
        properties.forEach((k, v) -> str.put(k, String.valueOf(v)));
        return CoreConfigLoader.fromProperties(str).realtimeConfiguration();
    }

    @Test
    void disabledByDefaultAndUsesPlatformDirectory() {
        var configuration = bind(Map.of());
        assertThat(configuration.channel()).isEmpty();
        assertThat(configuration.directory()).isNotBlank();
    }

    @Test
    void validatesChannelsAndStreamsBeforeCreatingResources() {
        assertThatThrownBy(() -> bind(Map.of("surprising.realtime.stream", "0")))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> bind(Map.of("surprising.realtime.channel", "invalid")))
                .isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> bind(Map.of("surprising.realtime.control-channel", "aeron:ipc")))
                .isInstanceOf(RuntimeException.class);
        var configuration =
                bind(
                        Map.of(
                                "surprising.realtime.channel",
                                "aeron:ipc",
                                "surprising.realtime.control-channel",
                                "aeron:ipc",
                                "surprising.realtime.stream",
                                "2201"));
        assertThat(configuration.stream()).isEqualTo(2201);
    }
}
