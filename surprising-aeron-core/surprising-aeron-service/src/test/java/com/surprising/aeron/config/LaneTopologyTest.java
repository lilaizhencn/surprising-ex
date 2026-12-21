package com.surprising.aeron.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** 固定单分区路由及容量校验。 */
class LaneTopologyTest {
    @Test
    void stableIdsRouteDeterministically() {
        var topology = CoreConfiguration.standaloneLaneTopology();
        assertThat(topology.matchingEngineCount()).isOne();
        assertThat(topology.accountLaneCount()).isOne();

        assertThat(topology.matcherShardId(101)).isZero();
        assertThat(topology.matcherShardId(202)).isZero();
        assertThat(topology.accountLaneId(Long.MAX_VALUE)).isZero();
        assertThatThrownBy(() -> topology.accountLaneId(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> topology.matcherShardId(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidCapacitiesAreRejected() {
        assertThatThrownBy(() -> new LaneTopology(3, 4, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LaneTopology(4, 3, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LaneTopology(4, 4, 3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
