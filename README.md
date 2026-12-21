# Surprising EX

> **Official Website**: [TokDou](https://tokdou.com) ([English](https://tokdou.com/en)) · **Live Exchange**: [ex.tokdou.com](https://ex.tokdou.com) · **Architecture Guides**: [Multi-Product-Line Deep Dive](https://tokdou.com/en/tutorials/surprising-ex-perpetual-contract-exchange-source-code-deep-dive) | [中文源码解析](https://tokdou.com/tutorials/surprising-ex-perpetual-contract-exchange-source-code-deep-dive) | [Market Data & Kafka](https://tokdou.com/en/tutorials/surprising-ex-market-data-websocket-kafka-deep-dive)

Surprising EX is a Java exchange backend built on an Aeron Cluster trading core. Each product line runs an isolated state machine with its own ordered command log, instruments, account state, matching books, and recovery data.

## Product Lines

| Product | Core Scope |
| --- | --- |
| Spot | Asset reservation, matching, and asset settlement |
| Linear perpetual | Quote-asset margin, positions, funding, and liquidation |
| Inverse perpetual | Base-asset margin, inverse accounting, funding, and liquidation |
| Linear delivery | Quote-asset margin and expiry settlement |
| Inverse delivery | Inverse accounting and expiry settlement |
| Options | Premiums, positions, exercise, and expiry settlement |

`LINEAR_PERPETUAL` is used by the local single-node launcher. Never reuse a product's data directory or source identity across different products.

## System Architecture

```mermaid
flowchart TB
    Clients[Web / Mobile / Admin / API Clients] --> Gateway[Gateway Process]
    Gateway --> Business[Trading / Account / Instrument / Price / Realtime / Lifecycle]
    Business --> Client[Aeron Command Clients]
    Maker[Maker Process] --> Client
    Client --> Cluster[Aeron Cluster Ordered Log]
    Cluster --> Archive[Archive Recordings]
    Cluster --> Core[Trading Core Process]
    Core --> Client
    Core --> Live[Committed Realtime Frames] --> Business
    Archive --> Export[Committed Trade Exporter] --> Business
    Business --> Views[Valkey Read Views / PostgreSQL Projections / Kafka]
    Views --> Gateway
    Business --> WS[Gateway WebSocket Delivery] --> Clients
    External[External Market Feeds] --> Business
    External --> Maker
    Gateway --> DB[Application PostgreSQL]
```

- **Trading authority**: Core is the single source of truth for balances, holds, positions, and matching. PostgreSQL and Valkey projections are query and workflow stores only.
- **Process topology**: A single-product deployment runs three processes: **Core**, **Gateway** (hosting trading, account, instrument, pricing, realtime, and derivatives lifecycle packages in-process), and **Maker**. Wallet is an external service.
- **Realtime vs. reliable export**: Lossy realtime delivery serves live subscriptions and read views; reliable history export reads from the committed Aeron Archive log with its own checkpoints.

## Maven Modules

| Directory | Type | Responsibility |
| --- | --- | --- |
| [surprising-parent](surprising-parent) | Parent POM | Dependency versions, build plugins, and shared constraints |
| [surprising-instrument-api](surprising-instrument-api/README.md) | Library | Product identity, instrument contracts, shared trading/price/account models, and contract math |
| [surprising-aeron-core](surprising-aeron-core/README.md) | Module group | Protocol, client, cluster service, tools, and benchmarks |
| [surprising-gateway](surprising-gateway/README.md) | Application | Auth, REST/WebSocket API, business services, pricing, realtime, and lifecycle |
| [surprising-maker](surprising-maker/README.md) | Application | Reference-market quoting and controlled load generation |

## Gateway 订单源码导航

每条产品线的 Spring 容器分别装配以下服务，源码位于 `surprising-gateway/src/main/java/com/surprising/trading/order/service/`。

| 业务入口 | 职责 |
| --- | --- |
| `OrderService` | 单笔下单、改单、撤单、平仓、预检及向 Core 提交命令 |
| `OrderBatchService` | 编码批量命令，按用户和批次分组撤单。定时撤单直接从 Core 取目标，用户批量撤销未成交订单时从读视图取目标 |
| `OrderQueryService` | 订单、成交、指标和命令结果查询，保留读视图水位及投影滞后检查 |
| `OrderAdminService` | 管理员撤单、预览和合约到期前的挂单清理 |

批量命令和单笔命令共用 `PreparedCommand`。稳定标识由 `StableOrderIdentity` 生成，`OrderCoreMapper` 统一转换回执。查询 Core 时单独处理超出保留期的结果。请求校验和查询校验各自保留原有的错误语义。

## Core Pipeline and Execution Ownership

Core runs as a **pure-Java (zero Spring / Nacos / RocksDB)** single-thread state machine on the Aeron Cluster Service (`TradingCoreOwner`) thread. Admission, synchronous order-book matching (`TradingCore.executeMatching` → `OrderBookEngine`), account settlement (`AccountBook`), funds verification (`SystemFunds`), and ordered commit execute inline on Owner with zero cross-thread queues or spin-wait handoffs. For Aeron internals (MediaDriver, Raft `ConsensusModule`, Archive, and snapshot recovery), see [How Aeron Works in Surprising EX](surprising-aeron-core/README.md#how-aeron-works-in-surprising-ex).

### Walkthrough: What Happens When a Place-Order Request Arrives

```mermaid
sequenceDiagram
    autonumber
    participant User as Client (Web / App / API)
    participant GW as TradingController -> OrderService
    participant Pool as OrderAeronGateway -> AeronClientPool
    participant Raft as Aeron ConsensusModule + Archive
    participant CB as AeronClusterEventHandler
    participant Core as TradingCoreOwner (Single Thread)
    participant Side as RealtimeOutbox & CoreProjectionExporter

    User->>GW: POST /api/v1/trading/orders
    Note over GW: Validate params, assign idempotent commandId, encode PLACE_ORDER
    GW->>Pool: send PLACE_ORDER frame
    Pool->>Raft: Aeron MediaDriver offer (correlationId)
    Note over Raft: Raft orders logPosition and clusterTime, Archive persists with CRC32C
    Raft-->>CB: onSessionMessage(session, clusterTime, buffer, header)
    Note over CB: CoreMessageDecoder zero-alloc decode + CommandFingerprint into OwnerIngressRing
    CB->>Core: pollCommands() (synchronous inline)
    Note over Core: 1. OrderCheckService (idempotency + freeze) / 2. OrderBookEngine (sync match) / 3. AccountBook (settle) / 4. SystemFunds (fundsDiff == 0)
    Core-->>Pool: ClusterServiceEgress.publishResponse(ownerEpoch)
    Pool-->>GW: Complete CompletableFuture(CoreResponse)
    GW-->>User: HTTP 200 OrderResponse (filled / open / rejected)
    Core-->>Side: Async UDP realtime to WS and Archive tail to Kafka / PostgreSQL
```

| Component | State and Work | Completion Boundary |
| --- | --- | --- |
| `TradingCoreOwner` / `TradingCore` | Command scheduling, dependency barriers, ordered retirement, Treasury, and result identities | Original cluster-log order |
| `OrderBookEngine` | Synchronous inline native order book and matching | Command-scoped `MatcherResult` consumed by `TradeSettlement` |
| `AccountBook` / `AccountState` | User balances, holds, orders, positions, and account risk for one product line | Inline settlement and rollback boundary |
| Realtime Transport | Publications, subscriptions, and copied frames | Transport only; no state mutation |

```mermaid
flowchart LR
    Ingress[OwnerIngressRing] --> Owner[TradingCoreOwner]
    Owner --> Window[IngressWindow]
    Window --> Admission[OrderCheckService]
    Admission --> Matcher[OrderBookEngine Direct Sync]
    Matcher --> Account[AccountBook Inline Settlement]
    Account --> Commit[OrderCommitService & SystemFunds]
    Commit --> Publish[Committed Output & Response]
```

Key processing invariants:
- **Ordered commit**: Matching alone is not terminal; commands retire in cluster-log order only after account settlement and Owner funds verification (`fundsDiff == 0`) succeed.
- **Derivatives and conditional flows**: Trigger/algo orders, funding settlement, risk scanning, liquidation, insurance, ADL, and contract expiry all dispatch through Core and execute on the same authoritative matching and accounting pipeline.
- **Cross-product transfers**: Product clusters are independent state machines. Preserve command identities (`FundsCommandIndex`) and reconcile unknown outcomes rather than retrying with a new identity.
- **Snapshots and recovery**: Core recovers from its own sectioned snapshots (validated by format, CRC, topology, and funds hashes) plus subsequent cluster log replay—never from application projections.
- **Fault handling**: Business rejections produce defined terminal results; transport timeouts are unknown outcomes requiring identity lookup; runtime or funds-audit faults propagate rather than fabricating commits.

## Build and Local Operation

Requires **HotSpot JDK 27**. Versions are managed in [surprising-parent/pom.xml](surprising-parent/pom.xml) (Aeron 1.54.3, Agrona 2.7.0, `exchange.core2:exchange-core:0.6.0`, Lombok 1.18.48, Spotless 3.12.0 / `google-java-format` 2.0.0 AOSP; Spring Boot 4.2.0 parent / Spring Cloud 2026.0.0 are used by Gateway and Maker only—Core is pure Java).

### 撮合依赖与本地数据

Maven 从中央仓库解析官方 `exchange-core`。构建只需当前仓库。Core 的 Owner 线程直接调用每个合约的 `OrderBookDirectImpl`，账户、风控、资金冻结、结算和回放仍由 Core 负责。GTC、IOC、FOK 由官方订单簿执行。GTX 在预撤单和改单撤旧之后检查对手最优价，触价或穿价时返回 `MATCHING_POST_ONLY_FAILED`，其余按 GTC 挂单。

订单簿快照使用版本 11，按合约编号保存原生订单簿。恢复时校验正文和各订单簿的 CRC32C、合约参数、活动订单、撮合状态哈希及 Core 业务哈希。旧版本快照会被拒绝。开发环境首次切换时使用新的空 Aeron 数据目录，避免重放旧环境的日志。

```bash
mvn -pl surprising-aeron-core/surprising-aeron-service -am package -DskipTests
```

Run the local integrated stack:

```bash
./scripts/local-perpetual.sh up
./scripts/local-perpetual.sh status
./scripts/local-perpetual.sh down
```

See [local perpetual deployment](deployment/local-perpetual/README.md) and [single-node test deployment](deployment/test-single-node/README.md) for prerequisites, migrations, and data-directory rules.

## Verification and Performance

Run module tests covering modified boundaries:

```bash
mvn -pl surprising-aeron-core/surprising-aeron-service -am test
mvn -pl surprising-gateway -am test
```

- Performance benchmark procedures: [AGENTS-performance.md](AGENTS-performance.md)
- Historical validation records and limits: [PERFORMANCE_VALIDATION.md](PERFORMANCE_VALIDATION.md)
