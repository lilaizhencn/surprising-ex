package com.surprising.aeron.benchmarks.workload;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import java.util.ArrayList;

public final class OrderBookBootstrapLoader {
    private OrderBookBootstrapLoader() {}

    public static CoreOrderBookView load(Query query) {
        String snapshotId = "";
        String symbolCursor = "";
        long exportSequence = -1;
        ArrayList<CoreBookLevelView> levels = new ArrayList<>();
        while (true) {
            byte[] encoded =
                    query.execute(
                            CoreMessageType.ORDER_BOOK_BOOTSTRAP_QUERY,
                            CoreStateQueryCodec.encodeOrderBookBootstrapQuery(
                                    new CoreOrderBookBootstrapQuery(
                                            snapshotId,
                                            symbolCursor,
                                            20,
                                            CoreOrderBookQuery.MAX_DEPTH)));
            CoreOrderBookBootstrapPage page =
                    CoreStateQueryCodec.decodeOrderBookBootstrapPage(encoded);
            if (snapshotId.isEmpty()) {
                snapshotId = page.snapshotId();
                exportSequence = page.exportSequence();
            } else if (!snapshotId.equals(page.snapshotId())
                    || exportSequence != page.exportSequence()) {
                throw new IllegalStateException(
                        "order-book bootstrap snapshot changed during pagination");
            }
            levels.addAll(page.levels());
            if (page.complete()) return new CoreOrderBookView(exportSequence, levels);
            CoreGuards.rejectStateIf(
                    page.nextSymbolCursor().compareTo(symbolCursor) <= 0,
                    "order-book bootstrap cursor did not advance");
            symbolCursor = page.nextSymbolCursor();
        }
    }

    public @FunctionalInterface interface Query {
        public byte[] execute(CoreMessageType type, byte[] payload);
    }
}
