# Task 3 Code Review Report: Bar 生成、回调与实盘就绪性复审

> **Review Date**: 2026-07-16
> **Task**: Task 3 — 修复 Bar 聚合与回调时序
> **Scope**: valiant，7 个核心源码/测试文件，当前状态审查（行数增减不适用）
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `src/main/java/com/cyberquant/valiant/tool/Dispatcher.java` — Tick 分发、分钟/高级别 Bar 聚合、Strategy 回调和线程池管理。
2. `src/main/java/com/cyberquant/valiant/adapter/MdApi.java` — CTP 行情回调、Tick 构造与分发。
3. `src/main/java/com/cyberquant/valiant/type/Tick.java` — 行情字段和事件时间解析。
4. `src/main/java/com/cyberquant/valiant/type/Bar.java` — Bar 数据模型。
5. `src/main/java/com/cyberquant/valiant/utils/FileUtils.java` — 分钟 Bar 持久化和高级别 Bar 数据加载。
6. `src/main/java/com/cyberquant/valiant/Strategy.java` — Strategy 回调契约。
7. `src/test/java/com/cyberquant/valiant/tool/DispatcherTest.java` — Bar 与回调并发行为测试。

### 关联文档

- Spec: `spec.md` §3.1（功能性需求）、§3.2（非功能性需求）
- Tasks: `tasks.md` Task 3（3 个子任务、4 个验收标准）

### 关键设计决策（如有用户确认）

1. 本轮只审查和给出实盘准入建议，不修改生产代码。
2. 现有“同合约 Tick 串行、同批次 `onBar` 先于 `onBatch`、分钟写盘等待”视为已完成基础修复，不重复作为问题。
3. 实盘标准按事件时间正确性、回调全序、故障恢复和可观测性评估，而非仅按正常路径测试通过评估。

---

## 2. Round 1: Findings

> correctness-reviewer 产出的 finding 归入健壮性/契约破坏/需求符合度，quality-reviewer 产出的 finding 归入性能/工程规范。

### 2.1 性能类 (Performance)

**F-9** (P2) — 高级别 Bar 周期性全量扫描历史目录和当日文件
- **位置**: `Dispatcher.java:277`、`Dispatcher.java:296`、`FileUtils.java:44`、`FileUtils.java:79`
- **问题**: 每次聚合都扫描历史目录，并将当日分钟文件全量读取、解析后再截取窗口，成本随交易日、合约数和当日分钟数增长。
- **证据**: `Files.walk`、全文件 `readAllLines`/解析位于高级别 Bar 周期任务中；该 I/O/GC 尖峰会进一步放大分钟调度漂移。

**F-10** (P2) — Tick 热路径对象分配偏高且缺少容量基线
- **位置**: `MdApi.java:278`、`Tick.java:252`、`Dispatcher.java:162`
- **问题**: 每 Tick 经过 `JSONObject` 中间对象、时间格式化器、Latch 和多个任务包装对象。
- **证据**: 当前无 JFR/profile 和峰值吞吐基线，暂定 P2，但上线前应通过真实峰值 2–5 倍压测验证尾延迟和 GC。

### 2.2 健壮性类 (Robustness)

**F-1** (P0) — 调度延迟会把多个自然分钟压缩为一个错误分钟 Bar
- **位置**: `Dispatcher.java:198`、`Dispatcher.java:215`、`Dispatcher.java:223`、`Dispatcher.java:726`
- **问题**: 分钟任务只筛选 `tick.time < endTime`，没有窗口下界，也不按事件分钟分组；调度跨过多个分钟时只生成一个 Bar。
- **证据**: 若任务在 10:07 恢复，会把 10:05、10:06 Tick 合成时间为 10:06 的单个 Bar，随后删除两分钟 Tick，导致 10:05 永久丢失且 OHLCV 错误。

**F-3** (P0) — Tick 解析失败仍可能作为有效行情进入聚合
- **位置**: `Tick.java:228`、`Tick.java:260`、`Tick.java:269`、`MdApi.java:278`
- **问题**: 构造器吞掉字段解析异常并返回部分初始化对象；时间解析失败回退为本机当前时间，反而能通过新鲜度检查。
- **证据**: `MdApi` 无条件分发构造结果，Dispatcher 的有限校验无法识别所有部分对象，错误价格、持仓量或交易日可污染 Bar。

**F-5** (P1) — Strategy 异常和阻塞缺少租户级隔离
- **位置**: `Dispatcher.java:139`、`Dispatcher.java:143`、`Dispatcher.java:840`、`MdApi.java:290`
- **问题**: 一个 `onTick` 异常会中断后续 Strategy；慢/阻塞 Strategy 会积压共享执行资源，队列满后在记录 Tick 前拒绝任务。
- **证据**: Tick Strategy 遍历没有逐 Strategy `try/catch`；容量按 symbol 而非全局控制，拒绝最终只由行情回调记录日志，交易可能在行情缺口下继续。

**F-6** (P0) — 持久化损坏或部分读取可继续生成不完整高级别 Bar
- **位置**: `Dispatcher.java:231`、`Dispatcher.java:240`、`Dispatcher.java:248`、`FileUtils.java:44`、`FileUtils.java:50`
- **问题**: 分钟 Tick 在写盘前已删除并回调，写失败没有 WAL/重试；CSV 解析异常返回已解析前缀，调用方无法区分完整数据和部分数据。
- **证据**: 磁盘满、半行文件或部分写成功后，5 分钟/小时 Bar 可能缺分钟或缺 symbol，却仍被当成有效信号；失败也无法从原始 Tick 自动重建。

**F-8** (P1) — 行情断线恢复没有完整状态机和数据连续性验证
- **位置**: `MdApi.java:90`、`MdApi.java:115`、`MdApi.java:248`
- **问题**: 代码没有覆盖断线、重连、重新登录/订阅确认、断档检测、恢复前禁开仓等完整流程。
- **证据**: `OnFrontConnected` 主要服务首次注册 Future，`subscribed` 状态未形成可验证状态机；即使底层 API 自动重连，应用仍无法证明行情已恢复且中间无缺口。

### 2.3 工程规范类 (Standards)

**F-11** (P2) — 缺少实盘数据质量、容量和健康观测
- **位置**: `Dispatcher.java:96`、`Dispatcher.java:607`、`Dispatcher.java:856`
- **问题**: 缺少行情事件延迟、过滤原因、乱序/重复、队列深度/年龄、调度漂移、Bar 缺口、Strategy 耗时、写盘状态等指标。
- **证据**: 当前主要依赖日志和私有健康布尔值，无法可靠识别“进程存活但行情/Bar 已不可信”的灰色故障，也没有 readiness 和自动交易保护。

### 2.4 契约破坏类 (Contract)

**F-2** (P0) — Strategy 回调只有互斥，没有 Tick/Bar/批次统一 FIFO
- **位置**: `Dispatcher.java:164`、`Dispatcher.java:574`、`Dispatcher.java:578`
- **问题**: Tick 走每 symbol 串行队列，Bar 直接进入共享线程池，最后仅竞争非公平 Strategy monitor。
- **证据**: Bar 可能先于其包含 Tick 到达 Strategy，后提交批次也可能先获得锁；现有测试仅证明回调不重叠和单批 `onBar → onBatch`，未证明跨类型全序。

**F-4** (P1) — 可变 Tick/Bar 在 Strategy、聚合和持久化之间共享
- **位置**: `Bar.java:13`、`Dispatcher.java:139`、`Dispatcher.java:574`
- **问题**: Lombok `@Data` 暴露 setter，同一个 Tick/Bar/列表实例被多个异步消费者共享。
- **证据**: Strategy 可无意修改对象，影响后续 Strategy、分钟聚合或异步持久化；并发修改列表还可能导致不一致或异常。

**F-7** (P1) — 高级别 Bar 的时间和批次完整性语义不稳定
- **位置**: `Dispatcher.java:776`、`Dispatcher.java:499`、`Dispatcher.java:557`
- **问题**: 高级别 Bar 使用 `LocalDateTime.now()` 而非窗口事件时间；日终任务重启后可能立即执行并改变后续固定周期基准。
- **证据**: 相同历史窗口重算会得到不同时间，重启靠近收盘可能重复/部分生成日 Bar，难以实现幂等和精确回放。

### 2.5 需求/设计符合度类 (Spec Compliance)

**F-12** (P1) — 缺少空分钟、迟到/乱序、累计成交量重置的明确契约
- **位置**: `Dispatcher.java:211`、`Dispatcher.java:726`、`Tick.java:249`
- **问题**: 当前没有定义无成交分钟是否补 Bar、迟到 Tick 归属/丢弃规则、乱序容忍水位线、跨交易日累计量重置和 DCE 夜盘日期规则。
- **证据**: `lastTickMap` 按到达顺序更新，成交量直接做累计量差值；老 Tick、午夜延迟 Tick或交易日切换可能产生负量、错日或窗口污染。

---

## 3. Round 1 Fixes（如有修复）

无。本轮按用户要求只做实盘就绪性评审，未修改生产代码。

---

## 4. Round 2: Re-review（仅 Round 1 有 P0/P1 修复时执行）

无。Round 1 的 P0/P1 尚未修复，未进入 re-review。

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-1 | robustness | P0 | keep | 代码没有窗口下界或按分钟分组，调度延迟可稳定复现错误聚合。 |
| F-2 | contract | P0 | keep | 两条执行路径没有统一 per-Strategy FIFO，锁只保证互斥。 |
| F-3 | robustness | P0 | keep | 解析失败返回部分对象并使用本机当前时间兜底，可污染聚合。 |
| F-4 | contract | P1 | keep | 共享可变对象跨异步边界，Strategy 可影响其他消费者。 |
| F-5 | robustness | P1 | keep | 单 Strategy 无异常/阻塞隔离，拒绝后仍可能继续交易。 |
| F-6 | robustness | P0 | keep | 写前删除原始 Tick、无恢复日志，部分 CSV 又被当作有效输入。 |
| F-7 | contract | P1 | keep | 高级别 Bar 使用处理时间，日终调度不具备稳定幂等语义。 |
| F-8 | robustness | P1 | keep | 重连后没有应用级状态确认、断档检测和 fail-closed。 |
| F-9 | performance | P2 | follow-up | 明确存在复杂度增长，但需 profile 决定改造优先级。 |
| F-10 | performance | P2 | follow-up | 热路径分配明显，实际影响需基准测试量化。 |
| F-11 | standards | P2 | keep | 实盘必须识别数据已不可信但进程仍存活的状态。 |
| F-12 | spec-compl | P1 | keep | 事件时间、空窗和累计量边界未定义，无法证明 Bar 正确性。 |

---

## 6. 总体结论: NEEDS_CHANGES

当前正常路径的部分并发问题已改善，但事件时间聚合、回调全序、坏行情隔离和故障恢复仍存在实盘级缺口，因此结论为 **NO-GO**。

---

## 7. 正式问题

### P0（必须修复）

#### P0-1: 分钟 Bar 必须改为事件时间窗口聚合
- **维度**: robustness
- **位置**: `Dispatcher.java:198`
- **问题**: 调度时间直接决定窗口，延迟会合并/遗漏自然分钟。
- **证据**: 聚合条件只有上界，恢复时只生成一个 Bar。
- **建议**: 按 `(tradingDay, symbol, minuteStart)` 分桶，引入水位线和迟到策略；一次调度逐个补齐已关闭窗口，调度时钟只负责触发，不负责定义 Bar 时间。

#### P0-2: Strategy 回调必须进入统一的 per-Strategy FIFO
- **维度**: contract
- **位置**: `Dispatcher.java:164`、`Dispatcher.java:574`
- **问题**: Tick 与 Bar 走不同队列，无法保证状态机事件顺序。
- **证据**: monitor 非公平且只提供互斥。
- **建议**: 为每个 Strategy 建立单消费者邮箱/串行执行器，所有 Tick、Bar、Batch、生命周期事件附序号后进入同一队列，并定义积压和超时策略。

#### P0-3: Tick 解析必须严格失败，不得用本机当前时间掩盖错误
- **维度**: robustness
- **位置**: `Tick.java:228`、`Tick.java:260`
- **问题**: 部分对象和伪造新鲜时间可进入交易链路。
- **证据**: 构造器捕获异常后正常返回，时间失败回退 `now()`。
- **建议**: 使用显式解析结果/异常；校验必填字段、有限价格、交易日/事件时间、累计量；不合格行情隔离、计数并触发数据健康策略。

#### P0-4: Bar 输入和持久化必须具备完整性与可恢复性
- **维度**: robustness
- **位置**: `Dispatcher.java:231`、`FileUtils.java:44`
- **问题**: 写失败后原始数据已丢，部分文件仍可能产生交易信号。
- **证据**: 无 WAL、幂等键、原子提交或完整性标记。
- **建议**: 使用可重放日志或可靠存储；以 `(tradingDay,symbol,type,windowStart)` 做幂等键；提交成功后推进消费位点；高级别 Bar 只消费完整已确认分钟集合，损坏时 fail-closed。

### P1（应该修复）

1. 将 Tick、Bar 和批次改为不可变快照，禁止跨异步边界共享可变集合。
2. 隔离每个 Strategy 的异常、超时和背压；一个 Strategy 故障不得拖垮其他 Strategy，积压超过阈值时停止开新仓。
3. 明确事件时间契约：空分钟、迟到/乱序、重复 Tick、成交量回退、交易日/夜盘和跨午夜规则。
4. 高级别 Bar 使用确定性窗口结束时间，日/小时/5 分钟生成可重算、可去重、可回放。
5. 建立行情断线恢复状态机：连接、登录、订阅、首个有效 Tick、断档检测、恢复确认；未恢复前 readiness=false 并禁止开仓。
6. 将分钟到高级别 Bar 改为内存增量聚合或受控状态存储，避免依赖每次全量文件扫描。

### P2（建议改进）

1. 用 JFR/async-profiler 建立 Tick 热路径的吞吐、分配率、GC pause 和 p99 延迟基线，再消除 `JSONObject` 与任务包装等热点。
2. 增加行情质量、调度漂移、队列年龄、Bar 缺口、Strategy 回调、持久化、磁盘/FD/Heap/GC 指标及告警。
3. 增加进程 readiness、数据健康熔断和人工/自动恢复审计记录。

---

## 8. Follow-up Items

| ID | 内容 | 优先级 | 建议处理时机 |
|----|------|--------|-------------|
| F-9 | 高级别 Bar 增量聚合和历史目录索引 | P2 | P0/P1 完成后、容量压测前 |
| F-10 | Tick 热路径 profile 与对象分配优化 | P2 | 仿真盘前建立基线，按结果优化 |
| F-11 | 完整监控、readiness 和自动交易保护 | P1 | 任何实盘/灰度之前 |
| TEST-1 | 边界矩阵：分钟边界、70/130 秒调度延迟、乱序/重复/迟到、空分钟、夜盘跨日、累计量重置 | P0 | 与事件时间重构同步 |
| TEST-2 | 故障注入：慢/异常 Strategy、磁盘满、半行文件、kill -9、重连和行情断档 | P0 | 故障恢复实现后 |
| TEST-3 | 独立实现 golden-bar 对账、24–72 小时 soak、至少 5 个完整交易日仿真/影子运行 | P0 | 实盘准入前 |

---

## 9. Review Summary

- **Review 轮次**: 1 轮（Round 1 12 项 candidate finding → 修复 0 项 → 未进入 Round 2）
- **现有测试**: `mvn test` 通过，25 tests / 0 failures / 0 errors；这些测试尚未覆盖本报告列出的事件时间和故障注入矩阵
- **P0 修复**: 0 项，4 项待修复
- **P1 修复**: 0 项，5 项待修复
- **P2 keep**: 3 项
- **Follow-up**: 6 项
- **最终结论**: NEEDS_CHANGES / NO-GO
