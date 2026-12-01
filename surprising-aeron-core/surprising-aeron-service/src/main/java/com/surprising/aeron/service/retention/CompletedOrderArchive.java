package com.surprising.aeron.service.retention;

import com.surprising.aeron.protocol.CommandFingerprint;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.change.AccountPartitionCommit;
import com.surprising.aeron.service.result.FundsCommandIndex;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;

/** 保存当前产品线近期终态身份和长期资金命令指纹。Owner 顺序维护两份内存索引。 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public final class CompletedOrderArchive implements AccountBook.TerminalOrderSink, AutoCloseable {
    // 两份内存身份由当前产品 Owner 管理，快照输出为独立字节。

    static final int MAX_COMPLETED_ORDERS = 65_536;
    private static final int VERSION = 4;
    private static final int MAX_CLIENT_ID_BYTES = 256;
    private final CompletedOrderStore completedOrders;
    private final FundsCommandIndex fundsCommands;

    public CompletedOrderArchive() { this(new CompletedOrderStore(), new FundsCommandIndex()); }

    public void activate() { fundsCommands.bindOwner(); }

    @Override
    public void accept(long orderId, long userId, String clientOrderId) {
        completedOrders.putIfAbsent(orderId, userId, normalizeClientId(clientOrderId));
    }

    @Override
    public void acceptBatch(AccountPartitionCommit.Delta delta) {
        for (int index = 0; index < delta.terminalOrderCount(); index++) {
            accept(delta.terminalOrderId(index), delta.terminalOrderUser(index), delta.terminalOrderClient(index));
        }
    }

    @Override
    public void completeSequence() { trimCompletedOrders(); }

    private void trimCompletedOrders() { completedOrders.trim(MAX_COMPLETED_ORDERS); }

    public boolean containsOrder(long orderId, long userId, String clientOrderId) {
        if (orderId <= 0) throw new IllegalArgumentException("invalid terminal order key");
        if (completedOrders.contains(orderId)) return true;
        String client = normalizeClientId(clientOrderId);
        return !client.isEmpty() && completedOrders.containsClient(userId, client);
    }

    public boolean orderIdInUse(long orderId) {
        if (orderId <= 0) throw new IllegalArgumentException("invalid terminal order key");
        return completedOrders.contains(orderId);
    }

    public int completedCount() { return completedOrders.size(); }

    public CommandFingerprint fundsCommand(long msb, long lsb) { return fundsCommands.get(msb, lsb); }

    public FundsCommandIndex.Match fundsCommandMatch(long msb, long lsb, CommandFingerprint fingerprint) {
        return fundsCommands.match(msb, lsb, fingerprint);
    }

    public CommandFingerprint fundsCommand(UUID commandId) {
        if (commandId == null) return null;
        return fundsCommand(commandId.getMostSignificantBits(), commandId.getLeastSignificantBits());
    }

    public void retainFundsCommand(long msb, long lsb, CommandFingerprint fingerprint) {
        fundsCommands.put(msb, lsb, fingerprint);
    }

    public void reserveFundsCommandIdentity() { fundsCommands.reserveNext(); }

    public void retainFundsCommand(UUID commandId, CommandFingerprint fingerprint) {
        if (commandId == null) throw new IllegalArgumentException("commandId is required");
        retainFundsCommand(commandId.getMostSignificantBits(), commandId.getLeastSignificantBits(), fingerprint);
    }

    public void assertHealthy() { fundsCommands.assertHealthy(); }

    @Override
    public void close() { fundsCommands.close(); }

    public byte[] encode() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream output = new DataOutputStream(bytes);
            output.writeInt(VERSION);
            completedOrders.write(output);
            fundsCommands.write(output);
            output.flush();
            return bytes.toByteArray();
        } catch (IOException exception) {
            throw new IllegalStateException("failed to encode terminal retention", exception);
        }
    }

    public static CompletedOrderArchive decode(byte[] encoded) {
        if (encoded == null) throw new IllegalArgumentException("terminal retention payload is required");
        try {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(encoded));
            if (input.readInt() != VERSION) throw new IllegalArgumentException("unsupported terminal retention version");
            CompletedOrderStore completedOrders = readCompletedOrders(input);
            int fundsCommandCount = input.readInt();
            if (fundsCommandCount < 0 || (long) fundsCommandCount * (16 + CommandFingerprint.LENGTH) != input.available()) {
                throw new IllegalArgumentException("invalid funds command retention count");
            }
            FundsCommandIndex fundsCommands = new FundsCommandIndex();
            try {
                for (int index = 0; index < fundsCommandCount; index++) {
                    UUID commandId = new UUID(input.readLong(), input.readLong());
                    byte[] fingerprint = input.readNBytes(CommandFingerprint.LENGTH);
                    if (fingerprint.length != CommandFingerprint.LENGTH || fundsCommands.get(commandId) != null) {
                        throw new IllegalArgumentException("invalid retained funds command");
                    }
                    fundsCommands.put(commandId, CommandFingerprint.fromBytes(fingerprint));
                }
                if (input.available() != 0) throw new IllegalArgumentException("trailing terminal retention bytes");
                return new CompletedOrderArchive(completedOrders, fundsCommands);
            } catch (RuntimeException | IOException failure) {
                fundsCommands.close();
                throw failure;
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("invalid terminal retention payload", exception);
        }
    }

    private static CompletedOrderStore readCompletedOrders(DataInputStream input) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > MAX_COMPLETED_ORDERS) throw new IllegalArgumentException("invalid terminal retention count");
        CompletedOrderStore completedOrders = new CompletedOrderStore();
        for (int index = 0; index < count; index++) {
            long id = input.readLong();
            long userId = input.readLong();
            int length = input.readInt();
            if (length < 0 || length > MAX_CLIENT_ID_BYTES) {
                throw new IllegalArgumentException("invalid terminal client id length");
            }
            byte[] text = input.readNBytes(length);
            if (text.length != length) throw new IllegalArgumentException("truncated terminal client id");
            if (!completedOrders.putIfAbsent(id, userId, new String(text, StandardCharsets.UTF_8))) {
                throw new IllegalArgumentException("duplicate terminal entity");
            }
        }
        return completedOrders;
    }

    private static String normalizeClientId(String clientId) {
        String normalized = clientId == null ? "" : clientId;
        // 较长的恢复或内部文本仍执行完整 UTF-8 长度校验，不截断原身份。
        if (normalized.length() <= 64) return normalized;
        if (com.surprising.aeron.protocol.CoreStateQueryCodec.utf8Length(normalized) > MAX_CLIENT_ID_BYTES) {
            throw new IllegalArgumentException("terminal client id is too long");
        }
        return normalized;
    }
}
