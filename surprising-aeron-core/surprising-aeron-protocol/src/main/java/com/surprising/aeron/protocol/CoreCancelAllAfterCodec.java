package com.surprising.aeron.protocol;

import com.surprising.aeron.protocol.CoreProtocolModels.*;
import com.surprising.aeron.protocol.WireCodec.*;
import java.util.*;

public final class CoreCancelAllAfterCodec {
    private static final int VERSION = 3;
    private static final int COMMAND_VERSION = 5;
    private static final int MAX_TEXT_BYTES = 64;

    private CoreCancelAllAfterCodec() {}

    public static byte[] encodeCommand(CoreCancelAllAfterCommand command) {
        Writer w =
                new Writer(64)
                        .intValue(COMMAND_VERSION)
                        .intValue(command.action().wireCode())
                        .text(command.symbolScope(), MAX_TEXT_BYTES, true)
                        .longValue(command.updatedAtEpochMillis());
        w.longValue(
                command.action() == CoreCancelAllAfterAction.SET
                        ? command.countdownMillis()
                        : command.expectedRevision());
        return w.toByteArray();
    }

    public static CoreCancelAllAfterCommand decodeCommand(byte[] payload) {
        Reader reader = new Reader(payload);
        reader.version(COMMAND_VERSION);
        CoreCancelAllAfterAction action = CoreCancelAllAfterAction.fromWireCode(reader.intValue());
        String scope = reader.text(MAX_TEXT_BYTES, true);
        long now = reader.longValue();
        CoreCancelAllAfterCommand command =
                switch (action) {
                    case SET -> CoreCancelAllAfterCommand.set(scope, reader.longValue(), now);
                    case CLAIM -> CoreCancelAllAfterCommand.claim(scope, reader.longValue(), now);
                    case RETRY -> CoreCancelAllAfterCommand.retry(scope, reader.longValue(), now);
                    case COMPLETE ->
                            CoreCancelAllAfterCommand.complete(scope, reader.longValue(), now);
                };
        reader.requireConsumed();
        return command;
    }

    public static byte[] encodeQuery(
            long userId, String symbolScope, long dueAtEpochMillis, int limit) {
        return new Writer(64)
                .intValue(VERSION)
                .longValue(userId)
                .text(Objects.requireNonNullElse(symbolScope, ""), MAX_TEXT_BYTES, true)
                .longValue(dueAtEpochMillis)
                .intValue(limit)
                .toByteArray();
    }

    public static Query decodeQuery(byte[] payload) {
        Reader reader = new Reader(payload);
        reader.version(VERSION);
        Query query =
                new Query(
                        reader.longValue(),
                        reader.text(MAX_TEXT_BYTES, true),
                        reader.longValue(),
                        reader.intValue());
        reader.requireConsumed();
        return query;
    }

    public static byte[] encodeList(List<CoreCancelAllAfterView> values) {
        Writer w = new Writer(8 + values.size() * 48).intValue(VERSION).intValue(values.size());
        for (CoreCancelAllAfterView v : values) {
            w.longValue(v.userId())
                    .text(v.symbolScope(), MAX_TEXT_BYTES, true)
                    .intValue(v.status().wireCode())
                    .longValue(v.triggerAtEpochMillis())
                    .longValue(v.updatedAtEpochMillis())
                    .longValue(v.revision());
        }
        return w.toByteArray();
    }

    public static List<CoreCancelAllAfterView> decodeList(byte[] payload) {
        Reader reader = new Reader(payload);
        reader.version(VERSION);
        int count = reader.count("cancel-all-after", 1_000_000);
        List<CoreCancelAllAfterView> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            values.add(
                    new CoreCancelAllAfterView(
                            reader.longValue(),
                            reader.text(MAX_TEXT_BYTES, true),
                            CoreCancelAllAfterStatus.fromWireCode(reader.intValue()),
                            reader.longValue(),
                            reader.longValue(),
                            reader.longValue()));
        }
        reader.requireConsumed();
        return List.copyOf(values);
    }

    public record Query(long userId, String symbolScope, long dueAtEpochMillis, int limit) {
        public Query {
            CoreGuards.rejectIf(
                    userId < 0
                            || symbolScope == null
                            || dueAtEpochMillis < 0
                            || limit < 1
                            || limit > 1000,
                    "invalid cancel-all-after query");
        }
    }
}
