package com.surprising.aeron.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.product.api.ProductLine;
import java.util.List;
import org.junit.jupiter.api.Test;

class CoreTriggerOrderCodecTest {
    @Test
    void roundTripsTriggerOrderStateAndQueries() {
        CoreTriggerOrderStateView state =
                new CoreTriggerOrderStateView(
                        501,
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        "tp-501",
                        "oco-1",
                        "1",
                        CoreOrderSide.SELL,
                        CoreTriggerOrderType.TAKE_PROFIT,
                        CoreTriggerCondition.GREATER_OR_EQUAL,
                        70_000,
                        0,
                        0,
                        0,
                        0,
                        0,
                        CoreOrderType.MARKET,
                        CoreTimeInForce.IOC,
                        0,
                        10,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreTriggerOrderStatus.PENDING,
                        0,
                        0,
                        0,
                        "",
                        0,
                        0,
                        1_000,
                        1_000,
                        1,
                        CoreTriggerPriceSource.LAST);
        assertThat(CoreTriggerOrderCodec.decodeState(CoreTriggerOrderCodec.encodeState(state)))
                .isEqualTo(state);
        assertThat(CoreTriggerOrderCodec.encodedStateLength(state))
                .isEqualTo(CoreTriggerOrderCodec.encodeState(state).length);
        assertThat(
                        CoreTriggerOrderCodec.decodeList(
                                CoreTriggerOrderCodec.encodeList(List.of(state))))
                .containsExactly(state);
        CoreTriggerOrderQuery query = new CoreTriggerOrderQuery(0, "1", 501, 10);
        assertThat(CoreTriggerOrderCodec.decodeQuery(CoreTriggerOrderCodec.encodeQuery(query)))
                .isEqualTo(query);
        CoreTriggerOrderQuery expiryQuery =
                new CoreTriggerOrderQuery(
                        0, "", 0, 10, CoreTriggerOrderStatus.PENDING, 1_700_000_000_000L);
        assertThat(
                        CoreTriggerOrderCodec.decodeQuery(
                                CoreTriggerOrderCodec.encodeQuery(expiryQuery)))
                .isEqualTo(expiryQuery);
    }

    @Test
    void rejectsTruncatedTriggerState() {
        CoreTriggerOrderStateView state =
                new CoreTriggerOrderStateView(
                        501,
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        "",
                        "",
                        "1",
                        CoreOrderSide.SELL,
                        CoreTriggerOrderType.STOP_LOSS,
                        CoreTriggerCondition.LESS_OR_EQUAL,
                        60_000,
                        0,
                        0,
                        0,
                        0,
                        0,
                        CoreOrderType.MARKET,
                        CoreTimeInForce.IOC,
                        0,
                        10,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreTriggerOrderStatus.PENDING,
                        0,
                        0,
                        0,
                        "",
                        0,
                        0,
                        1_000,
                        1_000,
                        1);
        byte[] encoded = CoreTriggerOrderCodec.encodeState(state);
        assertThatThrownBy(() ->
                        CoreTriggerOrderCodec.decodeState(
                                java.util.Arrays.copyOf(encoded, encoded.length - 1)))
                .isInstanceOf(ProtocolException.class);
    }

    @Test
    void rejectsArchivedTriggerLayouts() {
        CoreTriggerOrderStateView state =
                new CoreTriggerOrderStateView(
                        501,
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        "old",
                        "",
                        "1",
                        CoreOrderSide.SELL,
                        CoreTriggerOrderType.TAKE_PROFIT,
                        CoreTriggerCondition.GREATER_OR_EQUAL,
                        70_000,
                        0,
                        0,
                        0,
                        0,
                        0,
                        CoreOrderType.MARKET,
                        CoreTimeInForce.IOC,
                        0,
                        10,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreTriggerOrderStatus.PENDING,
                        0,
                        0,
                        0,
                        "",
                        0,
                        0,
                        1_000,
                        1_000,
                        1);
        byte[] versionThree = CoreTriggerOrderCodec.encodeState(state);
        byte[] versionTwo =
                java.util.Arrays.copyOf(versionThree, versionThree.length - Integer.BYTES);
        versionTwo[0] = 2;
        assertThatThrownBy(() -> CoreTriggerOrderCodec.decodeState(versionTwo))
                .isInstanceOf(ProtocolException.class);
        for (int version : new int[] {1, 2}) {
            byte[] query =
                    CoreTriggerOrderCodec.encodeQuery(new CoreTriggerOrderQuery(0, "1", 0, 10));
            query[0] = (byte) version;
            assertThatThrownBy(() -> CoreTriggerOrderCodec.decodeQuery(query))
                    .isInstanceOf(ProtocolException.class);
        }
    }

    @Test
    void roundTripsLifecycleCommand() {
        assertThat(
                        CoreTriggerOrderCodec.decodeLifecycle(
                                CoreTriggerOrderCodec.encodeLifecycle(501, 1_700_000_000_000L)))
                .containsExactly(501L, 1_700_000_000_000L);
        assertThat(
                        CoreTriggerOrderCodec.decodeExecute(
                                CoreTriggerOrderCodec.encodeExecute(
                                        501, 8, 70_000, 1_700_000_000_001L)))
                .containsExactly(501L, 8L, 70_000L, 1_700_000_000_001L);
    }

    @Test
    void materializesCreationTemplateWithClusterTime() {
        CoreTriggerOrderStateView template =
                new CoreTriggerOrderStateView(
                        501,
                        ProductLine.LINEAR_PERPETUAL,
                        1001,
                        "tp-501",
                        "",
                        "1",
                        CoreOrderSide.SELL,
                        CoreTriggerOrderType.TAKE_PROFIT,
                        CoreTriggerCondition.GREATER_OR_EQUAL,
                        70_000,
                        0,
                        0,
                        0,
                        0,
                        0,
                        CoreOrderType.MARKET,
                        CoreTimeInForce.IOC,
                        0,
                        10,
                        CoreMarginMode.CROSS,
                        CorePositionSide.NET,
                        CoreTriggerOrderStatus.PENDING,
                        0,
                        0,
                        0,
                        "",
                        0,
                        0,
                        0,
                        0,
                        1);

        var command =
                new PlaceTriggerOrderCommand(
                        template.triggerOrderId(),
                        template.clientTriggerOrderId(),
                        template.ocoGroupId(),
                        template.instrumentId(),
                        template.side(),
                        template.triggerType(),
                        template.triggerCondition(),
                        template.triggerPriceTicks(),
                        template.activationPriceTicks(),
                        template.callbackRatePpm(),
                        template.orderType(),
                        template.timeInForce(),
                        template.priceTicks(),
                        template.quantitySteps(),
                        template.marginMode(),
                        template.positionSide(),
                        template.expiresAtEpochMillis(),
                        template.priceSource());
        var decoded =
                CoreTriggerOrderCodec.decodePlacement(
                        CoreTriggerOrderCodec.encodePlacement(command));
        CoreTriggerOrderStateView materialized =
                decoded.materialize(ProductLine.LINEAR_PERPETUAL, 1001, 1_700_000_000_000L);

        assertThat(materialized.createdAtEpochMillis()).isEqualTo(1_700_000_000_000L);
        assertThat(materialized.updatedAtEpochMillis()).isEqualTo(1_700_000_000_000L);
    }
}
