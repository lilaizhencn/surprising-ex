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

## 2026-12-21 账户提交、结算和回滚缓冲精简

### 结论与场景

**部分验证**。基于 master 的 `13c787463`。计划核对单账户实例下的成交、资金、终态与队列排空。沿用上节单成员节点启动参数、Maven 打包和 `ClusterCapacityMain` 命令，使用独立临时数据目录，关闭投影导出。HotSpot 27.0.1、G1、LINEAR_PERPETUAL、MATCH_STREAM，4 线程和 4 连接，128 合约、100 用户、种子 9901，在途上限 256。预热 5 秒，稳定窗口从 Unix 毫秒 1797835450053 开始，持续 10 秒。运行时报告一个撮合引擎和一个账户实例。

### 业务与系统指标

稳定窗口内 2,018,009 笔委托到达终态，每秒 201,800.9 笔。排空另完成 259 笔，耗时 1.326 毫秒。合计报单、接收及完成各 2,018,268 笔，成交 1,009,134 对。含 1,280 条行情命令，共提交和完成 2,019,548 条消息。窗口满载占比 86.16%，观测在途峰值 256。结束时撮合派发、撮合完成、命令上下文和账户队列深度均为零。未采集完整队列峰值。

### 延迟

客户端请求到终态，单位为微秒，取稳定窗口样本。

| 方向 | 样本数 | p50 | p90 | p95 | p99 | p99.9 | 最大 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 买 | 1,008,983 | 1,029 | 1,390 | 3,071 | 6,037 | 8,953 | 24,494 |
| 卖 | 1,009,026 | 1,076 | 1,480 | 3,192 | 6,103 | 9,584 | 17,154 |
| 总计 | 2,018,009 | 1,051 | 1,440 | 3,131 | 6,070 | 9,396 | 24,494 |

### 资源

主测未挂探针。另用 `CorePerpetualEndToEndBenchmark 1000 100 1` 和 JFR profile、dumponexit 诊断，2,000 笔订单完成，待撮合为零。`jfr summary` 显示时长不足一秒，执行样本 23、分配样本 73、GC 1 次、DataLoss 0。`jfr view hot-methods` 中 LongIntHashMap.probe、OrderCommand.placeOrderCheck、AccountLaneCoordinator.completeMatcherPendingReservations 各 1 个样本，无法据此定位瓶颈。JFR SHA-256 为 `2a6ba702c45517efe83443b4b25dde9a9e1fb5892de6e920c818262511a262e7`。摘要归档后清理临时数据。

### 正确性与缺口

客户端 failures、资金差额、残留盘口档位、未完成请求和瞬时重试均为零。未单独统计拒绝和超时。未注入穿仓、ADL 或真实节点重启。未采集三段延迟、长稳、CPU、锁、堆外、I/O、JIT、安全点和缓存行数据。相较上节，单次吞吐低约 1.7%，p99 增加 516 微秒。需要延长窗口并重复采样才能判断是否存在性能回退。

`mvn -o -pl surprising-aeron-core/surprising-aeron-service -am clean test` 上游 371 项通过，Core 1,182 项中 17 项失败、1 项错误，均在上一节基线内。两项批量订单测试改为检查非 Owner 线程读取。随后新增账户归属与重复提交测试，定向运行 Core 439 项全部通过，覆盖结算、资金矩阵、快照、恢复和重放。全量仍有元数据、回滚、终态、资金校验等既有失败，未通过完整验收。

## 2026-12-21 单账户提交与单队列调度

**部分验证**。在 master 的 `cd4569062` 上精简账户提交、控制命令、结算和撮合队列。核对成交、资金、提交顺序、终态、恢复及性能。原有全量测试失败仍在，性能持平尚未证实。

### 场景和执行

Apple M5 Pro，HotSpot 27.0.1.0.3，G1。执行 `mvn -o -pl surprising-aeron-core/surprising-aeron-benchmarks -am package -DskipTests`。沿用上一节的真实单成员启动命令和 `ClusterCapacityMain`，每轮独立临时目录，保留网络和 Archive，关闭投影导出。服务堆 512–1536 MiB，DEDICATED、YIELDING，命令窗口 256，输入批量 64。客户端堆 128–512 MiB，LINEAR_PERPETUAL、MATCH_STREAM、买卖 GTC 各半，128 合约、100 用户、种子 9901、4 线程、4 连接，在途上限 256。每轮一个撮合引擎、一份账户状态。前三轮预热 5 秒、测量 10 秒。另做一轮预热 10 秒、测量 30 秒并每秒读取 vm_stat。主测均未挂 profiler。

### 订单和成交

稳定窗口只统计到达终态的订单。含排空的报单数、接收数、完成数相等。成交对数按客户端累计值记录。满载占比指在途窗口已满的采样比例。时间起点为 Unix 毫秒。

| 轮次 | 起点 | 稳态完成 | 单/秒 | 含排空订单 | 成交对 | 含行情消息 | 排空单数 | 排空耗时 ns | 满载占比 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 1797837374833 | 1962367 | 196236.700 | 1962622 | 981311 | 1963902 | 255 | 1260042 | 0.8624 |
| 2 | 1797837399225 | 1724495 | 172449.500 | 1724752 | 862376 | 1726032 | 257 | 6249917 | 0.8849 |
| 3 | 1797837423691 | 2049229 | 204922.900 | 2049488 | 1024744 | 2050768 | 259 | 1632167 | 0.8600 |
| 4 | 1797837484140 | 6311102 | 210370.067 | 6311362 | 3155681 | 6315202 | 260 | 855583 | 0.8614 |

前三轮吞吐中位数 196,236.7 单/秒，比上节单次记录低 2.8%，p99 中位数 5,799 微秒，低 271 微秒。各轮含排空的成交约为每秒 98,119、86,184、102,458、105,186 对。前三轮结束后系统交换空间占用约 15,202 MiB，未记录各自的换页增量。第四轮稳态内首尾采样间系统换入增加 4,702 页、换出未增加，无法归因到某一进程。第四轮性能对比无效，前三轮仅作观测。持续满载时在途上限限制发压，客户端可能漏计排队等待时间，不能推断 Core 容量上限。

### 风控清算与底层消息

四轮资金差额、残留盘口档位、客户端失败、瞬时重试和未完成请求均为零。含行情的消息提交数和完成数一致。每轮在途峰值 256，排空后撮合派发、撮合完成、命令上下文和账户队列深度均为零。

### 客户端请求到终态延迟

下表仅取稳定窗口，单位为微秒。

| 轮次 | 方向 | 样本数 | p50 | p90 | p95 | p99 | p99.9 | 最大 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 买 | 981183 | 1105 | 1472 | 2032 | 5767 | 11116 | 22315 |
| 1 | 卖 | 981184 | 1158 | 1571 | 2213 | 5828 | 11862 | 22642 |
| 1 | 总计 | 1962367 | 1130 | 1527 | 2129 | 5799 | 11558 | 22642 |
| 2 | 买 | 862248 | 1245 | 1869 | 2621 | 5771 | 12664 | 22052 |
| 2 | 卖 | 862247 | 1300 | 1981 | 2799 | 5910 | 12664 | 22085 |
| 2 | 总计 | 1724495 | 1271 | 1929 | 2713 | 5840 | 12664 | 22085 |
| 3 | 买 | 1024615 | 1055 | 1404 | 1950 | 5537 | 9322 | 27459 |
| 3 | 卖 | 1024614 | 1102 | 1492 | 2075 | 5713 | 9879 | 24313 |
| 3 | 总计 | 2049229 | 1078 | 1453 | 2018 | 5636 | 9543 | 27459 |
| 4 | 买 | 3155562 | 1012 | 1361 | 2072 | 5623 | 8830 | 23560 |
| 4 | 卖 | 3155540 | 1061 | 1458 | 2224 | 5705 | 9478 | 21282 |
| 4 | 总计 | 6311102 | 1036 | 1415 | 2154 | 5664 | 9240 | 23560 |

### 资源和正确性

另跑 `CorePerpetualEndToEndBenchmark 1000 100 1`，堆 256–1024 MiB，`-XX:StartFlightRecording=settings=profile,filename=core.jfr,dumponexit=true`。进程内完成 2,000 单，待撮合为零。`jfr summary` 时长 1 秒，执行样本 27，分配样本 130，GC 1 次，DataLoss 0。`jfr view hot-methods` 中 OrderCommand.isMatchingSubmitted、InstrumentIds.parse、IdIndex.prepareClientKeyInLane 各 1 个样本，无法定位瓶颈或证明零分配。JFR SHA-256 为 `9396cd7961e508a5841fb92c3b5c0c8d8a54e03926928a558ad3c21e6fcca321`。节点均已退出，临时数据和录制文件归档摘要后移至本机废纸篓。

`mvn -o -pl surprising-aeron-core/surprising-aeron-service -am clean test` 上游 371 项通过。Core 1,183 项中 1,165 项通过，17 项失败、1 项错误，逐项比对与本轮基线一致，涉及元数据租约、批量订单、回滚、资金校验、实时终态和 Gateway 源码边界等。另以同模块 `-Dtest` 定向执行队列、账户、结算、风险、资金矩阵、快照、恢复和重放等测试，Core 510 项通过。Gateway、Maker 仅随基准模块打包，未跑其全量测试。未测试真实节点故障重启、穿仓与 ADL 收敛。未独立计数拒绝与超时，未采集完整三段延迟、队列峰值、CPU、锁、堆外、I/O、JIT、安全点、缓存行和长稳数据。后续在无换页干扰的环境重复测量。
