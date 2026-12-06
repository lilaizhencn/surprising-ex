package com.surprising.aeron.service.query;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.service.core.*;
import com.surprising.aeron.service.core.identity.IdIndex;
import com.surprising.aeron.service.instrument.CoreInstrument;
import com.surprising.aeron.service.market.MarkPrice;
import com.surprising.aeron.service.order.*;

/** 同一次查询共用的市场输入，由 Owner 捕获配置查询副本、行情引用和资产编号，派发后只读使用。 */
public final class MarketInputs {
    private final org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<
                    CoreInstrument>
            instruments;
    private final org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<MarkPrice>
            marks;
    final java.util.Map<String, Integer> assetIds;

    private MarketInputs(
            org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<CoreInstrument>
                    instruments,
            org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<MarkPrice> marks,
            java.util.Map<String, Integer> assetIds) {
        this.instruments = instruments;
        this.marks = marks;
        this.assetIds = java.util.Map.copyOf(assetIds);
    }

    public static MarketInputs capture(
            AccountBook accountBook, IdIndex identities, Iterable<String> instrumentIds) {
        var instruments =
                new org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<
                        CoreInstrument>();
        var marks =
                new org.eclipse.collections.impl.map.mutable.primitive.IntObjectHashMap<
                        MarkPrice>();
        var assets = new java.util.HashMap<String, Integer>();
        for (String instrumentId : instrumentIds) {
            Integer symbolId = identities.findSymbolId(instrumentId);
            if (symbolId == null || instruments.containsKey(symbolId)) continue;
            CoreInstrument instrument = accountBook.instrument(instrumentId);
            instruments.put(symbolId, instrument == null ? null : instrument.captureForQuery());
            marks.put(symbolId, accountBook.markPrice(symbolId));
            Integer assetId =
                    instrument == null ? null : identities.findAssetId(instrument.settleAsset());
            if (assetId != null) assets.put(instrument.settleAsset(), assetId);
        }
        return new MarketInputs(instruments, marks, assets);
    }

    CoreInstrument instrument(int symbolId) {
        return instruments.get(symbolId);
    }

    MarkPrice mark(int symbolId) {
        return marks.get(symbolId);
    }
}
