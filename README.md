# Surprising EX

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
| [surprising-instrument-api](surprising-instrument-api/README.md) | Library | Product identity, instrument contracts, snapshots, and contract math |
| [surprising-trading-api](surprising-trading-api/README.md) | Library | Trading, account, transfer, and settlement contracts and rules |
| [surprising-aeron-core](surprising-aeron-core/README.md) | Module group | Protocol, client, cluster service, tools, and benchmarks |
| [surprising-price-api](surprising-price-api/README.md) | Library | Index/mark price contracts, event models, and Kafka consumers |
| [surprising-gateway](surprising-gateway/README.md) | Application | Auth, REST/WebSocket API, business services, pricing, realtime, and lifecycle |
| [surprising-maker](surprising-maker/README.md) | Application | Reference-market quoting and controlled load generation |

## Core Pipeline and Thread Ownership

| Owner | State and Work | Completion Boundary |
| --- | --- | --- |
| Cluster Service / `TradingCoreOwner` | Command scheduling, dependency barriers, ordered retirement, Treasury, and result identities | Original cluster-log order |
| Matcher Shard (`OrderBookRouter`) | Native order book and matching | Matching result and settlement handoff |
| Account Lane (`SettlementLaneWorker`) | User balances, holds, orders, positions, and account risk | Account result and commit ack |
| Realtime Transport | Publications, subscriptions, and copied frames | Transport only; no state mutation |

```mermaid
flowchart LR
    Ingress[OwnerIngressRing] --> Owner[TradingCoreOwner]
    Owner --> Window[IngressWindow]
    Window --> Admission[OrderCheckService]
    Admission --> Matcher[OrderBookRouter]
    Matcher --> Settlement[SettlementLaneWorker]
    Settlement --> Commit[OrderCommitService]
    Commit --> Treasury[SystemFunds on Owner]
    Treasury --> Publish[Committed Output & Response]
```

Key processing invariants:
- **Ordered commit**: Matching alone is not terminal; commands retire in cluster-log order only after required Account Lane settlements and Owner funds verification succeed.
- **Derivatives and conditional flows**: Trigger/algo orders, funding settlement, risk scanning, liquidation, insurance, ADL, and contract expiry all dispatch through Core and execute on the same authoritative matching and accounting pipeline.
- **Cross-product transfers**: Product clusters are independent state machines. Preserve command identities (`FundsCommandIndex`) and reconcile unknown outcomes rather than retrying with a new identity.
- **Snapshots and recovery**: Core recovers from its own sectioned snapshots (validated by format, CRC, topology, and funds hashes) plus subsequent cluster log replay—never from application projections.
- **Fault handling**: Business rejections produce defined terminal results; transport timeouts are unknown outcomes requiring identity lookup; runtime or funds-audit faults propagate rather than fabricating commits.

## Build and Local Operation

Requires **HotSpot JDK 27**. Versions are managed in [surprising-parent/pom.xml](surprising-parent/pom.xml) (Spring Boot 4.1.2, Spring Cloud 2025.1.4, Aeron 1.54.0, Agrona 2.7.0, and `exchange.core2:exchange-core:0.5.19-emporia`).

Install the local `exchange-core-lilaizhencn` fork before building:

```bash
mvn -f ../exchange-core-lilaizhencn/pom.xml install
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
