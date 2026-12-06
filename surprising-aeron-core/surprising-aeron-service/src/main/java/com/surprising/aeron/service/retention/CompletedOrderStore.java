package com.surprising.aeron.service.retention;

import com.surprising.aeron.protocol.CoreGuards;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Owner 独占的近期终态订单身份 FIFO。 */
final class CompletedOrderStore {
    private long maximumIndexedId;
    static final int DEFAULT_INITIAL_CAPACITY = 8192;
    private int[] entityBuckets, entityNext, entityPrevious;
    private int[] entityBucketBySlot;
    private int head, size;
    private long[] ids, users;
    private String[] clients;
    private int[] buckets, next;
    private int[] clientBucketBySlot, clientPrevious;

    CompletedOrderStore() {
        this(DEFAULT_INITIAL_CAPACITY);
    }

    CompletedOrderStore(int initialCapacity) {
        int capacity = 128;
        while (capacity < initialCapacity) capacity = Math.multiplyExact(capacity, 2);
        entityBuckets = new int[capacity * 2];
        entityNext = new int[capacity];
        entityPrevious = new int[capacity];
        entityBucketBySlot = new int[capacity];
        java.util.Arrays.fill(entityBucketBySlot, -1);
        ids = new long[capacity];
        users = new long[capacity];
        clients = new String[capacity];
        buckets = new int[capacity * 2];
        next = new int[capacity];
        clientBucketBySlot = new int[capacity];
        java.util.Arrays.fill(clientBucketBySlot, -1);
        clientPrevious = new int[capacity];
    }

    int size() {
        return size;
    }

    boolean contains(long id) {
        return entitySlot(id) >= 0;
    }

    boolean containsClient(long user, String client) {
        return clientSlot(user, client) >= 0;
    }

    boolean putIfAbsent(long id, long user, String client) {
        if (entitySlot(id) >= 0) return false;
        CoreGuards.rejectIf(
                id <= 0 || user <= 0 || client == null, "invalid retained terminal order");
        if (size == ids.length) grow();
        int slot = (head + size++) & (ids.length - 1);
        ids[slot] = id;
        users[slot] = user;
        clients[slot] = client;
        maximumIndexedId = Math.max(maximumIndexedId, id);
        indexEntity(slot);
        indexClient(slot);
        return true;
    }

    void trim(int maximum) {
        while (size > maximum) {
            unlinkEntity(head);
            unlinkClientSlot(head);
            clients[head] = null;
            next[head] = 0;
            head = (head + 1) & (ids.length - 1);
            size--;
        }
    }

    private int entityBucket(long id) {
        return org.agrona.collections.Hashing.hash(id, entityBuckets.length - 1);
    }

    private int entitySlot(long id) {
        if (id > maximumIndexedId) return -1;
        for (int link = entityBuckets[entityBucket(id)]; link != 0; link = entityNext[link - 1]) {
            int slot = link - 1;
            if (ids[slot] == id) return slot;
        }
        return -1;
    }

    private void indexEntity(int slot) {
        int bucket = entityBucket(ids[slot]);
        entityBucketBySlot[slot] = bucket;
        int nextSlot = entityBuckets[bucket];
        entityPrevious[slot] = 0;
        entityNext[slot] = nextSlot;
        if (nextSlot != 0) entityPrevious[nextSlot - 1] = slot + 1;
        entityBuckets[bucket] = slot + 1;
    }

    private void unlinkEntity(int slot) {
        int previous = entityPrevious[slot], following = entityNext[slot];
        if (previous == 0) entityBuckets[entityBucketBySlot[slot]] = following;
        else entityNext[previous - 1] = following;
        if (following != 0) entityPrevious[following - 1] = previous;
        entityPrevious[slot] = entityNext[slot] = 0;
        entityBucketBySlot[slot] = -1;
    }

    private int bucket(long user, String client) {
        int hash = 31 * Long.hashCode(user) + client.hashCode();
        hash ^= hash >>> 16;
        return hash & (buckets.length - 1);
    }

    private int clientSlot(long user, String client) {
        for (int link = buckets[bucket(user, client)]; link != 0; link = next[link - 1]) {
            int slot = link - 1;
            if (users[slot] == user && clients[slot].equals(client)) return slot;
        }
        return -1;
    }

    private void unlinkClientSlot(int slot) {
        if (clientBucketBySlot[slot] < 0) return;
        int bucket = clientBucketBySlot[slot];
        int previous = clientPrevious[slot];
        int following = next[slot];
        if (previous == 0) buckets[bucket] = following;
        else next[previous - 1] = following;
        if (following != 0) clientPrevious[following - 1] = previous;
        next[slot] = 0;
        clientPrevious[slot] = 0;
        clientBucketBySlot[slot] = -1;
    }

    private void indexClient(int slot) {
        if (clients[slot].isEmpty()) {
            clientBucketBySlot[slot] = -1;
            clientPrevious[slot] = 0;
            return;
        }
        int bucket = bucket(users[slot], clients[slot]);
        int following = buckets[bucket];
        clientBucketBySlot[slot] = bucket;
        clientPrevious[slot] = 0;
        next[slot] = following;
        if (following != 0) clientPrevious[following - 1] = slot + 1;
        buckets[bucket] = slot + 1;
    }

    private void grow() {
        int capacity = Math.multiplyExact(ids.length, 2);
        long[] newIds = new long[capacity], newUsers = new long[capacity];
        String[] newClients = new String[capacity];
        for (int i = 0; i < size; i++) {
            int slot = (head + i) & (ids.length - 1);
            newIds[i] = ids[slot];
            newUsers[i] = users[slot];
            newClients[i] = clients[slot];
        }
        ids = newIds;
        users = newUsers;
        clients = newClients;
        next = new int[capacity];
        clientBucketBySlot = new int[capacity];
        java.util.Arrays.fill(clientBucketBySlot, -1);
        clientPrevious = new int[capacity];
        buckets = new int[capacity * 2];
        head = 0;
        entityBuckets = new int[capacity * 2];
        entityNext = new int[capacity];
        entityPrevious = new int[capacity];
        entityBucketBySlot = new int[capacity];
        java.util.Arrays.fill(entityBucketBySlot, -1);
        for (int i = 0; i < size; i++) {
            indexEntity(i);
            indexClient(i);
        }
    }

    void write(DataOutputStream out) throws IOException {
        out.writeInt(size);
        for (int i = 0; i < size; i++) {
            int slot = (head + i) & (ids.length - 1);
            out.writeLong(ids[slot]);
            out.writeLong(users[slot]);
            byte[] text = clients[slot].getBytes(StandardCharsets.UTF_8);
            out.writeInt(text.length);
            out.write(text);
        }
    }
}
