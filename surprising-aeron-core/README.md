# Aeron Trading Core

The module group contains protocol, client, service, tools, and benchmarks. Each of the six product lines runs an isolated Cluster, account state, and order books. Core consumes the replicated command log and owns matching, account settlement, idempotency, snapshots, and recovery. HTTP, database workflows, quote generation, price production, and lifecycle scheduling live outside Core.

## Modules

| Module | Responsibility |
| --- | --- |
| [Protocol](surprising-aeron-protocol/README.md) | Commands, responses, queries, and realtime frames |
| [Client](surprising-aeron-client/README.md) | Cluster sessions, identities, response correlation, and realtime transport |
| [Service](surprising-aeron-service/README.md) | Runtime ownership, admission, matching, accounting, and recovery |
| [Tools](surprising-aeron-tools/README.md) | Probes, diagnostics, and replay utilities |
| [Benchmarks](surprising-aeron-benchmarks/README.md) | Local benchmarks and real-Cluster qualification |

## How Aeron Works in Surprising EX

Aeron is **not** just a network socket library here—it provides the complete **deterministic state-machine replication (SMR) backbone** for each product line:

1. **Zero-copy transport (`MediaDriver`)**: Moves binary command/response frames between processes via shared-memory ring buffers (IPC) or UDP without JVM heap churn.
2. **Ordered consensus (`ConsensusModule`)**: Runs Raft across cluster members, assigns a single deterministic `logPosition` and `clusterTime` to every command, and elects the Leader.
3. **Durable command log (`Aeron Archive`)**: Sequentially records the committed ingress stream to disk with CRC32C checksums (`term-length=16m`), enabling crash recovery, follower catch-up, and offline replay.
4. **Single-thread execution (`ClusteredServiceContainer`)**: Feeds committed log entries in exact order into `AeronClusterEventHandler`, which synchronously drives `TradingCoreOwner` (admission → matching → settlement → `fundsDiff == 0` audit) on **one thread** with zero locks and zero cross-thread queues.

### 1. Runtime Architecture & Data Paths

```mermaid
flowchart TB
    subgraph ClientProc["Client Process (Gateway / Maker / Tools)"]
        App["Business Service"] --> Pool["AeronClientPool / SurprisingAeronClient"]
        Pool --> ClientMD["Client MediaDriver (IPC / UDP)"]
    end

    subgraph CoreProc["Core Node Process (Pure Java, 1 Product Line)"]
        subgraph AeronLayer["Aeron Cluster Infrastructure (AeronCoreLifecycle)"]
            MD["MediaDriver (DEDICATED / SHARED_NETWORK)"]
            CM["ConsensusModule (Raft Log Ordering & Leader Election)"]
            Arch["Aeron Archive (Sequential Disk Log + CRC32C)"]
            CSC["ClusteredServiceContainer (Single Service Thread)"]
        end

        subgraph EngineLayer["Deterministic Trading State Machine (Single Thread)"]
            Handler["AeronClusterEventHandler (ClusteredService Callbacks)"]
            Ingress["OwnerIngressRing + CoreMessageDecoder"]
            Owner["TradingCoreOwner + TradingCore"]
            Check["OrderCheckService (Idempotency & Freeze)"]
            Match["OrderBookEngine (Direct Sync Matching)"]
            Settle["AccountBook + SystemFunds (fundsDiff == 0)"]
            Egress["ClusterServiceEgress (Session Response)"]
        end

        subgraph SideOutputs["Non-Blocking Outputs"]
            RT["RealtimeOutbox -> AeronRealtimeSender (UDP Lossy)"]
            Exp["CoreProjectionExporter (Archive Tail -> Kafka / DB)"]
        end
    end

    ClientMD -- "1. Binary Command Frame" --> MD
    MD --> CM
    CM -- "2. Raft Replicate & Persist" --> Arch
    CM -- "3. Ordered Committed Log" --> CSC
    CSC -- "4. onSessionMessage()" --> Handler
    Handler --> Ingress --> Owner
    Owner --> Check --> Match --> Settle
    Settle -- "5. Terminal Result" --> Egress
    Egress -- "6. Response Frame" --> MD
    MD -- "7. Egress Reply" --> ClientMD

    Owner -. "Live Market / Account Events" .-> RT
    Arch -. "Committed Log Replay" .-> Exp
```

### 2. Command Execution Lifecycle (End-to-End)

```mermaid
sequenceDiagram
    autonumber
    participant Biz as Gateway / Maker
    participant Pool as AeronClientPool
    participant CM as ConsensusModule (Leader)
    participant Arch as Aeron Archive
    participant H as AeronClusterEventHandler
    participant Core as TradingCoreOwner (Single Thread)
    participant Eg as ClusterServiceEgress

    Biz->>Pool: submit(PLACE_ORDER, commandId, payload)
    Pool->>CM: offer binary frame (with correlationId)
    CM->>Arch: append & replicate committed log entry
    CM-->>H: onSessionMessage(session, clusterTime, buffer, header)
    Note over H: Zero-alloc decode + compute CommandFingerprint
    H->>Core: enqueue(OwnerIngressRing) & pollCommands()
    Note over Core: 1. Idempotency (FundsCommandIndex)<br/>2. Risk & balance freeze (OrderCheckService)<br/>3. Direct sync match (OrderBookEngine)<br/>4. Inline settlement (AccountBook)<br/>5. Conservation check (fundsDiff == 0)
    Core-->>Eg: publishResponse(sessionId, result, ownerEpoch)
    Eg-->>Pool: egress frame (filtered by Leader epoch)
    Pool-->>Biz: complete CompletableFuture(CoreResponse)
```

### 3. Snapshot & Crash Recovery Flow

```mermaid
flowchart LR
    Live["Running State Machine (TradingCore)"] -- "onTakeSnapshot()" --> Drain["Drain In-Flight Commands & Egress"]
    Drain --> Freeze["Freeze Consistent Accounts, Books & Funds Hashes"]
    Freeze --> Encode["SectionedCoreSnapshotCodec (Chunked + CRC)"]
    Encode --> SnapArch["Aeron Snapshot Archive"]

    Restart["Node Restart / Follower Join"] --> Load["onStart(cluster, snapshotImage)"]
    SnapArch --> Load
    Load --> Restore["SectionedCoreSnapshotRecovery (Validate CRC, ProductLine, Funds Hash)"]
    Restore --> Replay["ConsensusModule Replays Archive Log After Snapshot Position"]
    Replay --> Ready["Deterministic State Rebuilt (100% Identical)"]
```

### 4. Key Design Invariants

- **Why single-thread Core is faster**: Every command executes end-to-end inside one L1/L2-hot CPU thread (`~1.5 µs/order` in batch-20, `~4.4 µs/order` single-order). Removing matcher/lane queues eliminated cross-thread synchronization, cache-line bouncing, and spin-wait waste.
- **Why `DEDICATED` MediaDriver matters**: Under heavy batch throughput, `SHARED_NETWORK` shares one thread for UDP send/receive and starves Core (`~70%` duty cycle); `DEDICATED` isolates network I/O so Core reaches `~99%` real business duty cycle.
- **Why realtime and export are separated**: Lossy UDP realtime (`AeronRealtimeSender`) optimizes latency for WebSockets, while reliable projections (`CoreProjectionExporter`) tail the committed Archive log asynchronously so downstream DB/Kafka stalls can never slow down matching.

## Build and startup

Use HotSpot JDK 27; run Maven from the repository root.

```bash
mvn -pl surprising-aeron-core/surprising-aeron-service -am package -DskipTests
```

Prefer the [single-node launcher](../deployment/test-single-node/README.md) for an integrated environment. Explicitly configure product line, member hosts, node ID, and separate data directories. Core is pure Java (zero Spring/Nacos/RocksDB): `SurprisingCoreApplication` → `CoreConfigLoader` → `AeronCoreLifecycle` → `AeronClusterEventHandler.onStart` → `TradingCoreOwner.start`.

## Ownership and execution

Core runs synchronously on the single Aeron Cluster Service Owner thread (default `1M/1L`, zero worker threads or cross-thread spin-wait queues). Owner schedules commands, executes order-book matching directly via `TradingCore.executeMatching` → `OrderBookEngine`, settles balances/holds/orders/positions/risk inline via `AccountBook`, verifies `SystemFunds` conservation (`fundsDiff == 0`), and retires commands in original log order.

`OrderCommandQueue.IngressWindow` retains command leases, decoded slots, dependency indices, and response metadata. Order metadata uses captured command changes before consulting active indices; terminal orders must not depend on still being active.

## Snapshots and recovery

Drain the required prefix, establish a snapshot barrier, freeze consistent account and business state, and capture Matcher state at its fence. Audit the complete frozen image before encoding. Releasing a waiting barrier does not cancel a Matcher capture already running; do not admit new trading or snapshots before capture finishes.

`SectionedCoreSnapshotRecovery` validates format, CRC, byte budgets, product line, topology, business/funds hashes, and Matcher pairing. Restore books, Treasury, command identities, source progress, and business cursors from one boundary. Unsupported formats fail explicitly. Application databases are not the recovery authority.

## Verification

```bash
mvn -pl surprising-aeron-core/surprising-aeron-service -am test
```

See [performance requirements](../AGENTS-performance.md). Check funds, holds, positions, ownership, ordering, leases, terminal results, and snapshot/log recovery for the affected path.

## Architecture reference

See the [project architecture and class-level trading flows](../README.md). Historical validation notes describe their recorded versions, not guarantees for the current implementation.
