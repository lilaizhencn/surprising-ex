package com.surprising.aeron.service.retention;

import com.surprising.aeron.protocol.*;
import com.surprising.aeron.service.core.AccountBook;
import com.surprising.aeron.service.core.change.AccountPartitionCommit;
import com.surprising.aeron.service.result.FundsCommandIndex;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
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

    public CompletedOrderArchive() {
        this(new CompletedOrderStore(), new FundsCommandIndex());
    }

    public void activate() {
        fundsCommands.bindOwner();
    }

    @Override
    public void accept(long orderId, long userId, String clientOrderId) {
        completedOrders.putIfAbsent(orderId, userId, normalizeClientId(clientOrderId));
    }

    @Override
    public void acceptBatch(AccountPartitionCommit.Delta delta) {
        for (int index = 0; index < delta.terminalOrderCount(); index++) {
            accept(
                    delta.terminalOrderId(index),
                    delta.terminalOrderUser(index),
                    delta.terminalOrderClient(index));
        }
    }

    @Override
    public void completeSequence() {
        trimCompletedOrders();
    }

    private void trimCompletedOrders() {
        completedOrders.trim(MAX_COMPLETED_ORDERS);
    }

    public boolean containsOrder(long orderId, long userId, String clientOrderId) {
        CoreGuards.rejectIf(orderId <= 0, "invalid terminal order key");
        if (completedOrders.contains(orderId)) return true;
        String client = normalizeClientId(clientOrderId);
        return !client.isEmpty() && completedOrders.containsClient(userId, client);
    }

    public boolean orderIdInUse(long orderId) {
        CoreGuards.rejectIf(orderId <= 0, "invalid terminal order key");
        return completedOrders.contains(orderId);
    }

    public int completedCount() {
        return completedOrders.size();
    }

    public CommandFingerprint fundsCommand(long msb, long lsb) {
        return fundsCommands.get(msb, lsb);
    }

    public FundsCommandIndex.Match fundsCommandMatch(
            long msb, long lsb, CommandFingerprint fingerprint) {
        return fundsCommands.match(msb, lsb, fingerprint);
    }

    public CommandFingerprint fundsCommand(UUID commandId) {
        if (commandId == null) return null;
        return fundsCommand(
                commandId.getMostSignificantBits(), commandId.getLeastSignificantBits());
    }

    public void retainFundsCommand(long msb, long lsb, CommandFingerprint fingerprint) {
        fundsCommands.put(msb, lsb, fingerprint);
    }

    public void reserveFundsCommandIdentity() {
        fundsCommands.reserveNext();
    }

    public void retainFundsCommand(UUID commandId, CommandFingerprint fingerprint) {
        CoreGuards.rejectIf(commandId == null, "commandId is required");
        retainFundsCommand(
                commandId.getMostSignificantBits(),
                commandId.getLeastSignificantBits(),
                fingerprint);
    }

    public void assertHealthy() {
        fundsCommands.assertHealthy();
    }

    @Override
    public void close() {
        fundsCommands.close();
    }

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
        CoreGuards.rejectIf(encoded == null, "terminal retention payload is required");
        try {
            DataInputStream input = new DataInputStream(new ByteArrayInputStream(encoded));
            CoreGuards.rejectIf(
                    input.readInt() != VERSION, "unsupported terminal retention version");
            CompletedOrderStore completedOrders = readCompletedOrders(input);
            int fundsCommandCount = input.readInt();
            CoreGuards.rejectIf(
                    fundsCommandCount < 0
                            || (long) fundsCommandCount * (16 + CommandFingerprint.LENGTH)
                                    != input.available(),
                    "invalid funds command retention count");
            FundsCommandIndex fundsCommands = new FundsCommandIndex();
            try {
                for (int index = 0; index < fundsCommandCount; index++) {
                    UUID commandId = new UUID(input.readLong(), input.readLong());
                    byte[] fingerprint = input.readNBytes(CommandFingerprint.LENGTH);
                    CoreGuards.rejectIf(
                            fingerprint.length != CommandFingerprint.LENGTH
                                    || fundsCommands.get(commandId) != null,
                            "invalid retained funds command");
                    fundsCommands.put(commandId, CommandFingerprint.fromBytes(fingerprint));
                }
                CoreGuards.rejectIf(input.available() != 0, "trailing terminal retention bytes");
                return new CompletedOrderArchive(completedOrders, fundsCommands);
            } catch (RuntimeException | IOException failure) {
                fundsCommands.close();
                throw failure;
            }
        } catch (IOException exception) {
            throw new IllegalArgumentException("invalid terminal retention payload", exception);
        }
    }

    private static CompletedOrderStore readCompletedOrders(DataInputStream input)
            throws IOException {
        int count = input.readInt();
        CoreGuards.rejectIf(
                count < 0 || count > MAX_COMPLETED_ORDERS, "invalid terminal retention count");
        CompletedOrderStore completedOrders = new CompletedOrderStore();
        for (int index = 0; index < count; index++) {
            long id = input.readLong();
            long userId = input.readLong();
            int length = input.readInt();
            CoreGuards.rejectIf(
                    length < 0 || length > MAX_CLIENT_ID_BYTES,
                    "invalid terminal client id length");
            byte[] text = input.readNBytes(length);
            CoreGuards.rejectIf(text.length != length, "truncated terminal client id");
            CoreGuards.rejectIf(
                    !completedOrders.putIfAbsent(
                            id, userId, new String(text, StandardCharsets.UTF_8)),
                    "duplicate terminal entity");
        }
        return completedOrders;
    }

    private static String normalizeClientId(String clientId) {
        String normalized = Objects.requireNonNullElse(clientId, "");
        // 较长的恢复或内部文本仍执行完整 UTF-8 长度校验，不截断原身份。
        if (normalized.length() <= 64) return normalized;
        CoreGuards.rejectIf(
                com.surprising.aeron.protocol.CoreStateQueryCodec.utf8Length(normalized)
                        > MAX_CLIENT_ID_BYTES,
                "terminal client id is too long");
        return normalized;
    }
}
