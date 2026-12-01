# `surprising-aeron-core` 代码精简重构总结

## 一、精简成果总览（基于最新 `origin/master` `5f5094edd`）

本次重构在完整保留多 Account Lane / 分片 Matcher 异步并发流水线架构、二进制线协议、快照格式与外部 API 兼容的前提下，对 `surprising-ex/surprising-aeron-core` 全部 5 个子模块的生产代码（`src/main/java`）进行了无损精简：

| 子模块 | 精简前行数 | 精简后行数 | 净减少行数 | 精简比例 |
| --- | ---: | ---: | ---: | ---: |
| `surprising-aeron-service` | 52,115 | 45,476 | -6,639 | 12.74% |
| `surprising-aeron-protocol` | 9,177 | 7,876 | -1,301 | 14.18% |
| `surprising-aeron-client` | 2,840 | 2,410 | -430 | 15.14% |
| `surprising-aeron-tools` | 1,261 | 1,213 | -48 | 3.81% |
| `surprising-aeron-benchmarks` | 20,049 | 2,808 | -17,241 | 85.99% |
| **合计 (`src/main/java`)** | **85,442** | **59,783** | **-25,659** | **30.03%** |

---

## 二、主要重构内容

1. **清理历史重复微基准（`surprising-aeron-benchmarks`，-17,241 行）**
   - 保留 `scripts/start-product-line-providers.sh` 依赖的 `ProductLineLifecycleQaMain`（含 `W4LifecycleQaMain`、`OrderBookBootstrapLoader`）与核心集群容量压测 `ClusterCapacityMain` 闭包（11 个主类 + 10 个测试类），移除 87 个历史一次性/重复微基准类及对应微基准测试。
2. **抽取共享小端序读写器 `WireCodec` 收敛协议层（`surprising-aeron-protocol`，-1,301 行）**
   - 新增包级 `WireCodec`（`Writer` / `Reader`），替代多个 Codec 中复制粘贴的内部 `Reader` / `Writer`；
   - 重构 `CoreStateQueryCodec`、`CoreLiquidationWorkCodec`、`CoreTriggerOrderCodec`、`CoreAlgoOrderCodec`、`CoreCancelAllAfterCodec`、`CoreRiskScanControlCodec`、`CoreAdlQueryCodec`、`CoreRiskQueryCodec`、`CorePendingTransferCodec`、`RealtimeFrameCodec`、`CoreCommandResultCodec`、`TradingCommandCodec`，二进制线协议 100% 不变。
3. **精简客户端连接池与请求状态机（`surprising-aeron-client`，-430 行）**
   - 收敛 `AeronClientPool` 重复的查询/命令入队与构造器重载，合并 `AeronPoolRequest` 完成回调与清理逻辑。
4. **精简交易核心服务与工具（`surprising-aeron-service` & `tools`，-6,687 行）**
   - 扩展 `CoreStateHash`（`mixAll`、`mixMap`）精简 `TradingCoreState` 与 `StateQueries` 哈希样板；
   - 合并 `AccountLaneCoordinator.readAccountLane` 双分支重复、`AccountEntityQueries` 中 `order(long)` / `reservation(long)` 可见性查询重复、`TradeSettlement.cancelImmediateTakerIfNeeded`（供现货/衍生品结算服务共用）与 `FundsReconciliation.compareExact`；
   - 将字段级重复 `@Accessors(fluent = true, chain = false)` 提升至类级，收口单语句早退 guard、单行 getter/setter、冗余单行成员注释与未使用 `import`（保留所有类级 Javadoc 与并发/架构说明注释）。

---

## 三、回归验证记录

- **全链路编译**：`surprising-aeron-core`（全部 5 个子模块）、`surprising-gateway`、`surprising-maker` 的 `mvn test-compile` 全部通过。
- **单元测试**：`surprising-aeron-protocol`、`surprising-aeron-client`、`surprising-aeron-tools`、`surprising-aeron-benchmarks` 全部单元测试 100% 通过；`surprising-aeron-service` 1,600 个用例中 1,565 个通过，剩余失败均源自 `origin/master` 上游提交 `5f5094edd`（拆分 `BALANCE_NOT_FOUND` 拒绝码）与 `bc5b82cf0`（移动 `pendingRealtimeSnapshot` 字段至 `TradingCoreRealtimeCoordinator`）已有的测试漂移，非本次精简引入。
