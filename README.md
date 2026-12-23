# Surprising EX

> **Official Website**: [TokDou](https://tokdou.com) ([English](https://tokdou.com/en)) · **Live Exchange**: [ex.tokdou.com](https://ex.tokdou.com) · **Architecture Guides**: [Multi-Product-Line Deep Dive](https://tokdou.com/en/tutorials/surprising-ex-perpetual-contract-exchange-source-code-deep-dive) | [中文源码解析](https://tokdou.com/tutorials/surprising-ex-perpetual-contract-exchange-source-code-deep-dive) | [Market Data & Kafka](https://tokdou.com/en/tutorials/surprising-ex-market-data-websocket-kafka-deep-dive)

Surprising EX is a Java exchange backend built on an Aeron Cluster trading core. Each product line runs an isolated state machine with its own ordered command log, instruments, account state, matching books, and recovery data.

## Client Applications

| Application | Repository | Local path when cloned alongside `surprising-ex` |
| --- | --- | --- |
| Trading web app | [surprising-ex-web](https://github.com/lilaizhencn/surprising-ex-web) | `../surprising-ex-web/` |
| Admin console | [surprising-admin-web](https://github.com/lilaizhencn/surprising-admin-web) | `../surprising-admin-web/` |
| Mobile app (iOS and Android) | [surprising-client](https://github.com/lilaizhencn/surprising-client) | `../surprising-client/` |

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
| [pom.xml](pom.xml) | Parent and aggregator POM | Dependency versions, build plugins, and shared constraints |
| [surprising-instrument-api](surprising-instrument-api/README.md) | Library | Product identity, instrument contracts, shared trading/price/account models, and contract math |
| [surprising-aeron-core](surprising-aeron-core/README.md) | Module group | Protocol, client, cluster service, tools, and benchmarks |
| [surprising-gateway](surprising-gateway/README.md) | Application | Auth, REST/WebSocket API, business services, pricing, realtime, and lifecycle |
| [surprising-maker](surprising-maker/README.md) | Application | Reference-market quoting and controlled load generation |

## 依赖边界

- Gateway 的 PostgreSQL 仓储使用 Spring `JdbcClient` 执行参数化 SQL。分批写入和需要显式绑定 `PreparedStatement` 的操作使用同一数据源的 `JdbcTemplate`。事务由 Spring 管理，离线投影修复也使用同一套仓储。返佣查询单独设置超时，沿用业务事务的连接。
- `com.surprising.jdbc.JdbcRows` 处理时间、枚举和 record 投影映射。数据库结构由 SQL 脚本维护，Gateway 不再依赖 JPA 或 Hibernate ORM。
- 根 POM 继承 Spring Boot 的版本管理。Gateway 在进程内调用合约服务，Maker 通过 JDK `HttpClient` 调用 Gateway，无需 Spring Cloud、OpenFeign、客户端负载均衡或服务发现。提现风控仍由 `EmergencyWithdrawalCircuitBreaker` 独立处理。
- `surprising-instrument-api` 中的 `InstrumentRpcApi` 是普通 Java 接口。Maker 的 `GatewayInstrumentClient` 负责 HTTP 路径、超时和鉴权，`InstrumentSnapshotInitializer` 负责启动加载和定时刷新。共享模块只在 JSON 契约测试中使用 Jackson Databind。
- Gateway 使用 ZXing Core 编码二维码，使用 JDK `BufferedImage` 和 `ImageIO` 生成 PNG；Black-76 期权参考模型内置双精度 `erfc` 逼近，不再依赖 `commons-math3`；HTML 清洗、JWT 校验、Kafka 流处理仍使用各自专用库；R2 对象存储沿用 surprising-social 的 JDK `HttpClient` 和 SigV4 签名方案。公开内容从文件流式上传，保留 CDN 缓存头。C2C 私有附件使用独立的桶和凭据，预签名绑定文件大小、类型及禁止覆盖条件，读取上限为 10 MiB。
- Gateway 与 Maker 仅通过 Spring Boot Actuator 暴露 `health`/`info`/`metrics`（使用内置 Micrometer `SimpleMeterRegistry`，不引入 Prometheus 依赖与端点），并排除未使用的 `tomcat-embed-websocket`；Kafka 客户端排除未使用的 `zstd-jni` 和 `snappy-java`；Aeron 按模块引入（Client 仅含 `aeron-cluster` 与 `aeron-driver`，Service 与 Tools 额外包含 `aeron-archive`）。

Gateway 的 Kafka Streams 使用分平台的 RocksDB JNI。macOS 默认使用 `osx`，Linux 默认使用 `linux64`（glibc，打包阶段剔除未使用的 `ppc64le`/`riscv64`/`s390x` 原生库，保留 x86_64 和 ARM64）。升级 Kafka Streams 时同步核对 Gateway POM 中的 RocksDB 版本。

在 Mac 上为 Linux 构建时显式指定目标平台。两个平台的 `*-exec.jar` 文件名相同，发布前请确认目标平台。切回本机开发时去掉平台参数重新构建。

```bash
mvn -pl surprising-gateway -am clean package -DskipTests -Drocksdb.classifier=linux64
```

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

Requires **HotSpot JDK 27**. Versions are managed in [pom.xml](pom.xml) (Aeron 1.54.3, Agrona 2.7.0, `exchange.core2:exchange-core:0.6.0`, Lombok 1.18.48, Spotless 3.12.0 / `google-java-format` 2.0.0 AOSP; Spring Boot 4.2.1 parent manages application dependencies for Gateway and Maker. Core is pure Java).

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
