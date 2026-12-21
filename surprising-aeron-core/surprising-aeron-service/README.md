# Aeron Core Service

This is the authoritative trading node for one product line. Startup, commands, queries, and recovery share `TradingCore`. Paths below are relative to `src/main/java/com/surprising/aeron/`.

## 单产品执行与恢复

每条产品线固定使用一个撮合引擎和一份账户状态。所有用户的订单、资金和持仓由该产品的 Owner 按序处理。用户身份、资产和保证金边界保持独立。`CoreCapacities` 只配置撮合窗口、完成队列和账户队列容量。

`AccountBook` 直接持有一个 `AccountState`。订单、预留和持仓按实体 ID 查询。每个在途结算事件有独立的 `TradeSettlementChanges`，回收时清空变更并保留容量。`AccountTransactionRollback` 保存本命令首次修改前的值，回滚时先恢复账户数据，再恢复发布引用。

`OrderCommandQueue` 按登记顺序维护一条撮合提交链。准入未完成时保留就绪提示，队首完成或移除后推进后续命令。账户提交区分无变更、待确认和已确认。仅返回响应的批次不推进账户提交水位。控制命令在 Owner 上执行，收取结果时才发布变更和修订号。

快照和监控指标保留原有字段布局。恢复时校验撮合引擎数、账户分区数、账户段编号和校验和。多分区快照会在激活前被拒绝，不能直接用于此版本。升级前请核对现有快照，保留原始快照和日志。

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
