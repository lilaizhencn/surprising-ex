package com.surprising.marketmaker.provider.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.surprising.aeron.client.CoreCommandOutcome;
import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.trading.api.model.TradingApiModels.OrderBatchResponse;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MakerAeronTradingGatewayTest {
    @Test
    void batchReceiptPreservesItemOrderAndPartialFailures() {
        var id = UUID.randomUUID();
        var ids = List.of(91L, 92L);
        var result =
                new CoreOrderBatchResult(
                        List.of(
                                new CoreOrderBatchResult.Item(
                                        0,
                                        91L,
                                        0,
                                        0,
                                        ResponseStatus.APPLIED,
                                        CoreResultCode.NONE,
                                        null,
                                        List.of()),
                                new CoreOrderBatchResult.Item(
                                        1,
                                        92L,
                                        0,
                                        0,
                                        ResponseStatus.REJECTED,
                                        CoreResultCode.MATCHING_REJECTED,
                                        null,
                                        List.of())));
        var outcome =
                new CoreCommandOutcome.Terminal(
                        new CoreResponse(
                                ResponseStatus.APPLIED,
                                ResponseStatus.APPLIED,
                                CoreResultCode.NONE,
                                1L,
                                TradingOrderBatchCodec.encodeResult(result)));
        var receipt = MakerAeronTradingGateway.batchReceipt(id, ids, outcome);
        assertThat(receipt.prospectiveOrderIds()).isEqualTo(ids);
        var batch = (OrderBatchResponse) receipt.result();
        assertThat(batch.completed()).isOne();
        assertThat(batch.failed()).isOne();
        assertThat(batch.results().getFirst().success()).isTrue();
        assertThat(batch.results().getLast().success()).isFalse();
    }

    @Test
    void backpressurePreservesOfferResultWithoutDecoding() {
        var rejected =
                new CoreCommandOutcome.NotAccepted(
                        CoreCommandOutcome.NotAcceptedReason.CLIENT_BACKPRESSURED, -2L);
        var receipt =
                MakerAeronTradingGateway.batchReceipt(UUID.randomUUID(), List.of(91L), rejected);
        assertThat(receipt.outcome()).isEqualTo("NOT_ACCEPTED");
        assertThat(receipt.rawOfferResult()).isEqualTo(-2L);
        assertThat(receipt.result()).isNull();
    }
}
