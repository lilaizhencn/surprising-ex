## 2026-12-21 单产品固定单分区

### 结论与场景

**部分验证**。基于 master 的 c9cc779fe 清理可配置分区后，用真实单成员 Aeron 对 U 本位永续连续双向 GTC 下单，检查终态、队列、资金和订单簿。单次短测不证明性能持平、容量上限或长稳表现。测试数据与节点目录均独立，关闭外部投影导出。

HotSpot 27.0.1，G1，节点堆 512–1536 MiB，客户端堆 128–512 MiB。一个撮合引擎、一个账户分区、4 个发压线程、4 个连接、128 个合约、100 个用户、种子 9901。全局在途上限 256，预热 5 秒，测量 10 秒，随后排空。稳定窗口起点为 Unix 毫秒 1797834460980。计划要求所有请求完成、无失败、资金差额和残留盘口均为零。

使用 `mvn -o -pl surprising-aeron-core/surprising-aeron-benchmarks -am package -DskipTests` 打包。独立启动本地 service JAR，节点编号 0，地址 127.0.0.1，命令窗口 256，Owner 输入批量 64，DEDICATED 和 YIELDING。用基准 JAR 直接运行以下入口。

```sh
java -Xms128m -Xmx512m -XX:+UseG1GC --enable-native-access=ALL-UNNAMED \
  --add-opens=java.base/jdk.internal.misc=ALL-UNNAMED --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.util.zip=ALL-UNNAMED \
  -Dsurprising.aeron.product-line=LINEAR_PERPETUAL -Dsurprising.aeron.hostnames=127.0.0.1 \
  -Dsurprising.aeron.egress-hostname=127.0.0.1 -Dsurprising.aeron.capacity-workload=MATCH_STREAM \
  -Dsurprising.aeron.capacity-async-in-flight=256 -Dsurprising.aeron.capacity-instrumentId-count=128 \
  -Dsurprising.aeron.capacity-user-count=100 -Dsurprising.aeron.capacity-seed=9901 \
  -Dsurprising.aeron.capacity-warmup-seconds=5 -Dsurprising.aeron.capacity-duration-seconds=10 \
  -cp surprising-aeron-core/surprising-aeron-benchmarks/target/product-core-benchmarks.jar \
  com.surprising.aeron.benchmarks.workload.ClusterCapacityMain
```

### 业务与系统指标

| 项目 | 客户端实测 |
| --- | --- |
| 稳定窗口报单终态 | 2,052,756 笔，205,275.6 笔/秒 |
| 包含排空的成交 | 1,026,507 对，约 102,637 对/秒 |
| 包含排空的请求 | 2,053,014 笔委托和 1,280 条行情命令，提交及完成均为 2,054,294 |
| 账户记账次数、WAL 物理报文与带宽 | 未单独采集 |

窗口满载时间占比 85.11%，在途上限可能掩盖过载时的排队延迟。

### 延迟

客户端经 Aeron、撮合、结算至收到终态，稳定窗口 p50、p90、p95、p99、p99.9、最大值分别为 1056、1424、2662、5554、7888、22806 微秒。未拆分各阶段耗时。

### 资源

主测未挂探针。另用 `CorePerpetualEndToEndBenchmark 1000 100 1` 做进程内诊断，JFR 使用 profile 和 dumponexit。2000 笔订单完成，待撮合为零。`jfr summary` 记录 35 个执行样本、162 个分配样本和一次 GC。`jfr view hot-methods` 中 pendingReservationCompletion、FillCursor.reset 和 CommandIdIndex.removeAt 各有两个样本。采样约一秒，无法推断瓶颈或单笔分配量。主测未采集 GC 暂停占比、堆外内存、CPU、锁和 I/O。JFR SHA-256 为 `a2c6f71f7f73c074b07f142eea3492e10e66d537c7dfa6215dc63138cc629e28`，摘要归档后移除临时数据。

### 正确性与缺口

链路短测无失败，排空耗时约 1.34 毫秒，未完成请求、资金差额、残留盘口档位及结束时各队列深度均为零。未单独统计超时和拒绝类型。真实节点未注入穿仓、ADL 或重启故障。

Core 服务定向测试 438 项通过，覆盖资金矩阵、结算、快照、恢复、回放和查询。全量 1182 项中 19 项失败、1 项错误，按方法在 c9cc779fe 独立副本全部复现。Maker 179 项通过。Gateway 2370 项中 19 项失败、1 项错误、543 项跳过，仍为原有四组问题。后续需解决基线失败，并按相同负载延长稳定窗口和补齐资源采样。
