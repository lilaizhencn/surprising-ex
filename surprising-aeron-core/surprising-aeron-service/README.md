# Aeron Core Service

This is the authoritative trading node for one product line. Startup, commands, queries, and recovery share `TradingCore`. Paths below are relative to `src/main/java/com/surprising/aeron/`.

## Source map

| Step | Main classes / packages |
| --- | --- |
| Startup and shutdown | `config`, `bootstrap.AeronCoreLifecycle`, `SurprisingCoreApplication` |
| Cluster callback | `cluster.AeronClusterEventHandler` |
| Input scheduling | `service.core.TradingCoreOwner`, `TradingCore`, `support.ingress.OwnerIngressRing` |
| Order admission | `service.order.OrderCheckService`, `OrderCommand`, `OrderCommandQueue`, `OrderMatchingFlow`, `OrderBatchProcessor` |
| Account ownership | `service.account.AccountState`, `service.order.OrderCheckService` |
| Matching | `service.matcher.OrderBookEngine`, `TradingCore.executeMatching` |
| Settlement | `service.settlement.TradeSettlement`, `SpotTradeSettlementService`, `DerivativeTradeSettlementService` |
| Treasury and funding | `service.treasury`, `service.funding`, `service.insurance` |
| Risk and resolution | `service.risk`, `service.liquidation`, `service.adl` |
| Triggers and algorithms | `service.trigger`, `service.core.index` |
| Delivery and exercise | `service.settlement.ContractExpirySettlementService` |
| Commit and retention | `service.order.OrderCommitService`, `service.result`, `service.retention.CompletedOrderArchive` |
| Queries and output | `service.query.CoreQueryService`, `StateQueries`, `RiskQueries`, `OperationalQueries`, `LiquidationQueries`, `service.realtime`, `support.egress` |
| Snapshots | `service.snapshot`, `service.snapshot.state` |

## Command lifecycle

```mermaid
flowchart LR
    Callback[AeronClusterEventHandler] --> Owner[TradingCoreOwner]
    Owner --> Runtime[TradingCore]
    Runtime --> Admission[OrderCheckService]
    Admission --> Flow[OrderMatchingFlow / OrderCommand]
    Flow --> Matcher[OrderBookEngine Direct Sync]
    Matcher --> Account[AccountBook / AccountState]
    Account --> Commit[OrderCommitService]
    Commit --> Output[OrderCommitService.Publication / terminal response]
```

The callback preserves original log time, position, and input leases. Owner checks identity, source progress, dependencies, and capacity, then runs authoritative admission, direct synchronous matching (`OrderBookEngine`), inline account settlement (`AccountBook`), Treasury work, funds verification, and ordered publication on the single Cluster Service thread. A business rejection is not a runtime fault. A failed funds audit propagates and poisons the runtime via `fatalFailure`.

`AccountState` holds user assets and cross-margin state for the product line. Full cold state is materialized only at query, snapshot, or controlled recovery boundaries. `OrderMatchCallback` is reused across place, cancel, and replace and cannot be overwritten before matching completion and retirement.

## Commit details

`AccountBook` dispatches changed users/orders and original log metadata. Account receipts retain prepared slots and leases until Owner consumes them. Published position identities are deterministic. The committed and dispatched sequence numbers enforce commit order. Response-only batches capture results without advancing the account commit sequence.

## Idempotency and recovery

`CommandResultLog` retains recent results. `FundsCommandIndex` retains durable funds identities and immutable fingerprints; Owner alone accesses it after activation. Funds identity checks precede source-sequence checks. Capacity exhaustion is a system fault. Snapshots preserve complete UUID/fingerprint identities and cluster-log replay restores later work.

`CoreSnapshotLifecycle` waits for account settlement and matching to complete, freezes one consistent state, audits it, then encodes it. `SectionedCoreSnapshotRecovery` validates the envelope, sections, CRC, limits, product, topology, and business/funds hashes before activating candidate state.

## Configuration and verification

Defaults are in [application.yml](src/main/resources/application.yml) and loaded by pure-Java `CoreConfigLoader` (zero Spring/Nacos). `CoreConfiguration` sets window and queue capacities. `CoreRuntimeConfiguration` sets execution and snapshot budgets. `CoreTransportConfiguration` configures Aeron resources and `RealtimeConfiguration` controls optional output.

```bash
mvn -pl surprising-aeron-core/surprising-aeron-service -am test
```

Keep test-only copying, observation, and fault injection out of production APIs. Verify actual rollback, funds, account ownership, leases, ordered completion, and current-format recovery. Shut down workers before releasing borrowed slots and input leases; retain the first exception and suppressed failures.

## Architecture reference

See the [project architecture and class-level trading flows](../../README.md). Historical validation notes describe their recorded versions, not guarantees for the current implementation.
