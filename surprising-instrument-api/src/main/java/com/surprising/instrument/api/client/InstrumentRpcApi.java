package com.surprising.instrument.api.client;

import com.surprising.instrument.api.model.InstrumentApiModels.*;
import com.surprising.instrument.api.model.InstrumentResponse;
import com.surprising.product.api.ProductLine;

/** 合约查询契约。HTTP 路径与传输配置由调用方实现。 */
public interface InstrumentRpcApi {
    InstrumentResponse latest(int instrumentId, ProductLine productLine);

    default InstrumentQueryResponse list(InstrumentType type, InstrumentStatus status) {
        return list(null, type, status);
    }

    InstrumentQueryResponse list(
            ProductLine productLine, InstrumentType type, InstrumentStatus status);

    InstrumentTradeEncoding tradeEncoding(ProductLine productLine, int instrumentId, long changeId);

    InstrumentSnapshotResponse snapshot(ProductLine productLine);
}
