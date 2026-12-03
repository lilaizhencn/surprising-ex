package com.surprising.aeron.protocol;


import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.Reader;
import com.surprising.aeron.protocol.WireCodec.Writer;
import java.util.ArrayList;
import java.util.List;

public final class CorePendingTransferCodec {
    public static final int MAX_RESULTS = 256;

    private CorePendingTransferCodec() {}

    public static byte[] encodeQuery(int limit) {
        if (limit <= 0 || limit > MAX_RESULTS) throw new IllegalArgumentException("invalid pending transfer limit");
        return new Writer(Integer.BYTES).intValue(limit).toByteArray();
    }

    public static int decodeQuery(byte[] payload) {
        Reader r = new Reader(payload);
        int limit = r.intValue();
        r.requireConsumed();
        if (limit <= 0 || limit > MAX_RESULTS) throw new ProtocolException("invalid pending transfer limit");
        return limit;
    }

    public static byte[] encode(List<TransferFundsCommand> transfers) {
        if (transfers == null || transfers.size() > MAX_RESULTS) {
            throw new IllegalArgumentException("too many pending transfers");
        }
        Writer w = new Writer(4 + transfers.size() * 96).intValue(transfers.size());
        for (TransferFundsCommand t : transfers) {
            byte[] encoded = TradingCommandCodec.encodeTransferFunds(t);
            w.intValue(encoded.length).bytes(encoded);
        }
        return w.toByteArray();
    }

    public static List<TransferFundsCommand> decode(byte[] payload) {
        Reader r = new Reader(payload);
        int count = r.count("pending transfer", MAX_RESULTS);
        List<TransferFundsCommand> transfers = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int len = r.intValue();
            if (len <= 0) throw new ProtocolException("invalid pending transfer command length");
            r.require(len);
            transfers.add(TradingCommandCodec.decodeTransferFunds(payload, r.position(), len));
            r.skip(len);
        }
        r.requireConsumed();
        return List.copyOf(transfers);
    }
}
