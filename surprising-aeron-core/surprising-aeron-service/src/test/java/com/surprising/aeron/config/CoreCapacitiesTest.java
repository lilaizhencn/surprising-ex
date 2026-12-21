package com.surprising.aeron.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.service.core.AccountBook;
import org.junit.jupiter.api.Test;

/** 固定单分区路由及容量校验。 */
class CoreCapacitiesTest {
    @Test
    void stableIdsRouteDeterministically() {
        var topology = CoreConfiguration.standaloneCapacities();
        assertThat(topology.matchingEngineCount()).isOne();
        assertThat(topology.accountLaneCount()).isOne();

        assertThat(topology.matcherShardId(101)).isZero();
        assertThat(topology.matcherShardId(202)).isZero();
        org.assertj.core.api.Assertions.assertThatCode(
                        () -> AccountBook.requireUserId(Long.MAX_VALUE))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> AccountBook.requireUserId(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> topology.matcherShardId(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void invalidCapacitiesAreRejected() {
        assertThatThrownBy(() -> new CoreCapacities(3, 4, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CoreCapacities(4, 3, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CoreCapacities(4, 4, 3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
