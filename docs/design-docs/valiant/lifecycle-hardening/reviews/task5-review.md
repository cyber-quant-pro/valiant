# Task 5 Code Review Report: Bar 汇总生成与分发专项复核

> **Review Date**: 2026-07-17
> **Task**: Task 5 — 实盘行情与 Bar 管线加固
> **Scope**: valiant，7 个生产文件、4 个测试文件及关联设计文档
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `Dispatcher.java` — Tick 窗口、分钟/高级别 Bar、Strategy FIFO、checkpoint 与恢复。
2. `MinuteBarStore.java` — 分钟 Bar WAL、CRC、原子提交和恢复元数据。
3. `Tick.java`、`Bar.java`、`Strategy.java` — 行情解析、Bar 模型和回调契约。
4. `MdApi.java` — 行情接入、交易日准备和就绪状态。
5. `App.java` — 回测 Bar 分组与 Strategy 分发。
6. 4 个 Bar 专项测试类 — 分钟窗口、WAL、回放和 Tick 边界测试。

### 关联文档

- Spec: `spec.md` §3.1–3.2（Bar 正确性、恢复、FIFO 和实盘准入）
- Tasks: `tasks.md` Task 5（5 个子任务、9 个代码验收标准）

### 关键设计决策（如有用户确认）

1. 分钟 Bar WAL 是权威数据源，回调采用至少一次语义。
2. Strategy 以 `tradingDay + symbol + type + time` 作为幂等键。
3. 无 Tick 不生成分钟 Bar；连接和行情新鲜度用于开仓保护。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

**F-10** (P2) — Tick 热点路径使用全局锁并反复扫描窗口
- **位置**: `Dispatcher.java:234-261,264-326`
- **问题**: 所有品种先进入同一个 `publicationLock`，累计量校验对保留 Tick 多次线性扫描。
- **证据**: 多品种、高 Tick 速率或调度延迟时，接收成本随窗口积压增长；当前没有吞吐基准证明 100,000 Tick 水位足够。

### 2.2 健壮性类 (Robustness)

**F-01** (P0) — Strategy 失败批次可被后续 checkpoint 越过
- **位置**: `Dispatcher.java:211-261,881-899,1074-1090,1507-1524`
- **问题**: 某分钟回调失败时不推进 checkpoint，但 `acceptTick()` 和分钟任务没有阻止降级后的继续处理；后续成功分钟会把同类型、同交易日 checkpoint 推进到更晚时间。
- **证据**: 重启仅重放 `bar.time > checkpoint`，因此失败分钟会被永久跳过，破坏至少一次语义。

**F-02** (P0) — TAIL 重放可能缺失或以同一幂等键生成不同内容
- **位置**: `Dispatcher.java:695-731,1162-1177,1211-1218`
- **问题**: TAIL readiness 只在 14:59:03 任务运行时写入；任务前后崩溃可能漏发。readiness 只记录时间，不固化聚合截止点，恢复时却重新聚合交易日全部分钟 Bar。
- **证据**: 实时 TAIL 通常只含 14:58 及之前分钟，稍后恢复可能把 14:59 分钟纳入，但 Bar 幂等键仍相同。

**F-07** (P1) — 启动首个完整分钟可能少算成交量
- **位置**: `Dispatcher.java:281-291,437-458,579-590`
- **问题**: `prevVolume == 0` 是合法基线，但 `baselineVolume()` 用 `> 0` 判断是否存在，可能退化为首 Tick 自身累计量。
- **证据**: 首 Tick 已包含成交时，分钟量按 `lastVolume - firstVolume` 计算，遗漏首 Tick 前累计的成交；开盘首分钟也存在同类不确定性。

**F-09** (P1) — 部分聚合状态没有统一锁契约
- **位置**: `Dispatcher.java:281-283,385-392,437-455`
- **问题**: `partialMinuteWindows` 和关闭边界使用普通 `HashSet/HashMap`，部分路径在 `publicationLock` 内访问，部分路径在锁外访问。
- **证据**: 新合约首 Tick 与启动部分分钟清理并发时，存在数据竞争和容器并发访问风险。

### 2.3 工程规范类 (Standards)

**F-11** (P2) — `latestStoredMinute()` 的元数据语义可能偏小
- **位置**: `MinuteBarStore.java:67-68,160-170,289-295`
- **问题**: 批次按 symbol 后 time 排序，但文件名用首尾元素时间表示窗口，尾元素时间不一定是批次最大分钟。
- **证据**: 正常 Dispatcher 路径不会据此永久漏发，但方法名和返回语义不一致，对人工补写、迁移和运维诊断不安全。

### 2.4 契约破坏类 (Contract)

**F-04** (P1) — 延迟补分钟时实时、崩溃恢复和回测的顺序/批次边界不同
- **位置**: `Dispatcher.java:385-415,492-494,1074-1090`; `App.java:593-635`
- **问题**: 实时按 `tradingDay → symbol → minute` 一次分发多个分钟；恢复按 `minute → symbol` 逐分钟分发；回测又对同时间 Bar 随机打乱。
- **证据**: 依赖 `onBatch` 作为时间截面屏障或依赖跨品种顺序的 Strategy 会得到不同状态和信号。

**F-08** (P1) — 回测不满足实盘的快照隔离与交易日契约
- **位置**: `App.java:595-635`
- **问题**: 回测把同一可变 Bar/List 依次传给多个 Strategy，并用事件自然日设置 `App.tradingDay`。
- **证据**: 一个 Strategy 可污染后续 Strategy；夜盘 Bar 的自然日与交易日不一致时，策略观察到错误交易日。

### 2.5 需求/设计符合度类 (Spec Compliance)

**F-03** (P0) — TAIL/DAY 对所有品种硬编码统一收盘时间
- **位置**: `Dispatcher.java:461-469,695-731,1211-1218`
- **问题**: 所有合约统一在 14:59:03 和 15:00:05 聚合，没有交易所/品种交易时段模型。
- **证据**: 晚于 15:00 收盘的品种会提前生成并 checkpoint；例如中金所国债期货交易到 15:15，最终 DAY Bar 永久缺少尾段行情。

**F-05** (P1) — 高级别 Bar 没有完整性契约
- **位置**: `Dispatcher.java:665-687,707-731,755-760`
- **问题**: 5 分钟、小时、TAIL、DAY 只要窗口内存在一根分钟 Bar 就会生成，没有 expected/actual minute count、缺口状态或 incomplete 标记。
- **证据**: 无成交与行情断档无法区分；行情恢复后可能把不完整窗口作为正常高级别 Bar 交给 Strategy。

**F-06** (P1) — 低于 1 的合法价格无法进入 Bar 管线
- **位置**: `Dispatcher.java:329-340`
- **问题**: `lastPrice < 1` 被无条件判为非法，没有按产品类型或最小变动价位校验。
- **证据**: 若框架交易低权利金期权，合法 Tick 会被拒绝，相关 Bar 永久缺失。

---

## 3. Round 1 Fixes（如有修复）

无；本轮为只读专项审查。

---

## 4. Round 2: Re-review（仅 Round 1 有 P0/P1 修复时执行）

无；尚未实施修复。

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-01 | robustness | P0 | keep | 失败后仍可接收 Tick，后续单调 checkpoint 会越过失败分钟 |
| F-02 | robustness | P0 | keep | readiness 不固化 cutoff，恢复重算可能改变同键内容 |
| F-03 | spec-compl | P0 | keep | 代码全局硬编码 15:00，官方存在 15:15 收盘品种 |
| F-04 | contract | P1 | keep | 三条路径的排序与 `onBatch` 边界由代码直接可见 |
| F-05 | spec-compl | P1 | keep | 聚合只检查非空，没有完整性元数据 |
| F-06 | spec-compl | P1 | keep | 产品模型支持 OPTION，价格校验却使用全局常数 1 |
| F-07 | robustness | P1 | keep | 合法 0 基线与“未知”共用哨兵值 |
| F-08 | contract | P1 | keep | 回测共享可变对象且使用自然日 |
| F-09 | robustness | P1 | keep | 普通集合存在不一致同步路径 |
| F-10 | perf | P1 | keep as P2 | 风险成立，但需基准数据确定是否影响目标订阅规模 |
| F-11 | standards | P2 | keep | 元数据会偏小，但正常恢复边界阻止已恢复分钟再次写入 |

---

## 6. 总体结论: NEEDS_CHANGES

分钟 Bar 主链路已有较好的原子持久化、FIFO 与恢复骨架，但仍有 3 个 P0 和 6 个 P1；不应以当前实现直接通过真实资金实盘准入。

---

## 7. 正式问题

### P0（必须修复）

1. Strategy 失败批次可被后续 checkpoint 越过，永久漏发。
2. TAIL readiness/cutoff 不完整，崩溃恢复可能漏发或同键不同内容。
3. TAIL/DAY 使用全局固定收盘时间，晚收盘品种日 Bar 不完整。

### P1（应该修复）

1. 统一实时、恢复、回测的分钟排序和 `onBatch` 边界。
2. 为高级别 Bar 定义完整性/缺口契约。
3. 按产品元数据校验价格，不使用全局 `lastPrice >= 1`。
4. 修复首分钟累计量基线的 0/未知歧义。
5. 回测使用防御性快照和 `Bar.tradingDay`。
6. 统一部分分钟及关闭边界的锁保护。

### P2（建议改进）

1. 优化 Tick 热点路径并补充目标订阅规模下的压力测试。
2. 让 `latestStoredMinute()` 返回批次真实最大分钟。

---

## 8. Follow-up Items

| ID | 内容 | 优先级 | 建议处理时机 |
|----|------|--------|-------------|
| FU-01 | 独立行情源 golden-bar 对账，覆盖多交易所、多品种和夜盘 | 上线门禁 | 修复 P0/P1 后 |
| FU-02 | 24–72 小时长稳、断网、磁盘故障和慢 Strategy 演练 | 上线门禁 | SimNow 前 |
| FU-03 | 至少 5 个完整交易日 SimNow/影子运行 | 上线门禁 | 真实资金前 |
| FU-04 | 增加多 symbol 延迟、回调失败 checkpoint、15:15 收盘、TAIL 崩溃点测试 | P1 | 与代码修复同步 |

---

## 9. Review Summary

- **Review 轮次**: 1 轮（11 项 candidate finding，尚未修复）
- **P0 修复**: 0 项
- **P1 修复**: 0 项
- **P2 keep**: 2 项
- **Follow-up**: 4 项
- **最终结论**: NEEDS_CHANGES
