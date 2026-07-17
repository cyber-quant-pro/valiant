# Task 6 Code Review Report: 实盘 Bar 交付与聚合关键风险修复

> **Review Date**: 2026-07-17
> **Task**: Task 6 — 修复实盘 Bar 交付与聚合关键风险
> **Scope**: valiant，5 个生产文件及专项测试（含同工作树既有 App/Dispatcher 日志改动）
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `Dispatcher.java` — 连续 checkpoint、确定性分钟批次、合约级 TAIL/DAY 和回调熔断。
2. `BarSessionCalendar.java` — 显式交易所收盘规则和中金所国债到期日规则。
3. `MinuteBarStore.java` — 使用批次真实时间范围并严格读取恢复元数据。
4. `Contract.java` — 从 CTP 合约数据填充 `expireDate`。
5. `App.java` — 确定性回测批次、交易日和对象隔离，回调失败终止回放。

### 关联文档

- Spec: `spec.md` §3.1、§3.2（实盘安全和 Bar 交付需求）
- Tasks: `tasks.md` Task 6（5 个子任务、7 个验收标准）

### 关键设计决策（如有用户确认）

1. 任一 Strategy 回调失败后全局冻结本进程所有 Bar checkpoint，重启后从权威日志重放。
2. TAIL/DAY 以 `(type, tradingDay, symbol)` 保存 readiness 和 delivery checkpoint。
3. 中金所国债普通交易日 15:15 收盘，最后交易日 11:30 收盘；关键元数据缺失时 fail-closed。
4. 延迟调度仍使用单个串行任务保持顺序，但按自然分钟数加权占用有界 mailbox 容量。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

**F-4** (P1) — 延迟分钟任务绕过 mailbox 容量语义
- **位置**: `Dispatcher.java:enqueueDeferredMinuteBatches/SerialExecutor`
- **问题**: 多个分钟只占一个 permit，健康深度与实际回调数不一致。
- **证据**: 一个 Runnable 内循环任意数量分钟，而原 semaphore 按 Runnable 计数。

**F-6** (P1) — 每分钟全量扫描历史分钟 Bar
- **位置**: `Dispatcher.java:collectDueTradingDayAggregates`
- **问题**: 截止判断前按 symbol 扫描并分组全部历史 Bar。
- **证据**: 盘中复杂度随分钟数增长，且运行在聚合调度线程。

**F-10** (P2) — `latestStoredMinute` 全量反序列化
- **位置**: `MinuteBarStore.java:latestStoredMinute`
- **问题**: 方法在同步区内读取全部批次内容。
- **证据**: 当前生产恢复链已不调用该方法；若未来重新接入，应使用校验过的 manifest。

### 2.2 健壮性类 (Robustness)

**F-1** (P0) — `onBar` 失败后仍执行 `onBatch`
- **位置**: `Dispatcher.java:invokeStrategyBatch`
- **问题**: Strategy 可能在不完整状态下通过 `onBatch` 发起交易。
- **证据**: 原实现仅累计失败标志，在全部 `onBar` 后仍调用 `onBatch`，最后才降级。

**F-2** (P0) — 中金所国债最后交易日收盘时间错误
- **位置**: `BarSessionCalendar.java`
- **问题**: 国债期货最后交易日应在 11:30 收盘，不能沿用普通日 15:15。
- **证据**: 中金所 T/TL 等官方合约表均列明最后交易日交易时间为 9:30–11:30。

**F-8** (P1) — 未知 session 规则静默使用 15:00
- **位置**: `BarSessionCalendar.java:closeTime`
- **问题**: 未识别交易所或关键合约元数据会静默生成错误日 Bar。
- **证据**: 原默认分支对所有未知值返回 15:00。

### 2.3 工程规范类 (Standards)

**F-7** (P1) — Tick 新字段改变 Lombok 公共全参构造器
- **位置**: `Tick.java`
- **问题**: 新增内部 known 字段会改变公开构造器签名。
- **证据**: `@AllArgsConstructor` 会把新增字段加入生成参数，造成源码和二进制兼容风险。

**F-9** (P2) — checkpoint 阻断存在重复状态源
- **位置**: `Dispatcher.java` checkpoint 状态字段
- **问题**: 全局阻断与流级集合总是同时设置，实际决策只依赖全局状态。
- **证据**: 全局短路后流级判断不可独立生效。

**F-11** (P2) — 回测异常日志缺少 Strategy 身份
- **位置**: `App.java:dispatchReplayBatch`
- **问题**: 多 Strategy 回测无法定位失败消费者。
- **证据**: 原日志只有 symbol/time 或 barCount。

### 2.4 契约破坏类 (Contract)

**F-3** (P1) — readiness cutoff 只写不读
- **位置**: `Dispatcher.java:collectDueTradingDayAggregate`
- **问题**: 重启后按当前代码规则重新计算 cutoff，规则升级会改变已准备窗口内容。
- **证据**: readiness 文件已持久化但恢复路径未加载其值。

**F-5** (P1) — 回测回调失败后继续产出结果
- **位置**: `App.java:dispatchReplayBatch`
- **问题**: 回测和实盘对 Strategy 失败的契约不同，可能产生看似完整但无效的结果。
- **证据**: 原实现记录异常后继续其他回调和强制平仓。

### 2.5 需求/设计符合度类 (Spec Compliance)

无。

---

## 3. Round 1 Fixes（如有修复）

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-1 | P0 | onBar 失败仍 onBatch | 首错立即熔断、返回并跳过 onBatch | 异步失败窗口考虑不足 |
| F-2 | P0 | 到期日收盘错误 | 使用 Contract.expireDate 区分 11:30/15:15 | session 规则不完整 |
| F-3 | P1 | readiness 不读取 | per-symbol 加载并缓存持久化 cutoff | 恢复确定性遗漏 |
| F-4 | P1 | mailbox 容量绕过 | 按 batchCount 加权 reserve/release/pendingCount | 容量按任务而非事件计数 |
| F-5 | P1 | 回测失败继续 | 记录 Strategy 后抛异常终止回放 | 契约未统一 |
| F-6 | P1 | 每分钟全量扫描 | 盘中使用 lastMBarMap 元数据，到期才扫描源 Bar | 热路径成本遗漏 |
| F-7 | P1 | Tick 构造器变化 | 移除新增字段，基线状态放入内部窗口集合 | 公共 API 兼容遗漏 |
| F-8 | P1 | session 静默默认 | 显式注册交易所，未知/缺元数据抛异常 | fail-closed 边界遗漏 |
| F-9 | P2 | 重复阻断状态 | 删除流级阻断集合，仅保留全局熔断 | 状态模型重复 |
| F-11 | P2 | 日志缺 Strategy | 回测日志增加 Strategy 类名 | 可观测字段遗漏 |

---

## 4. Round 2: Re-review（仅 Round 1 有 P0/P1 修复时执行）

- F-1 至 F-9、F-11：两位 reviewer 定向验证修复通过。
- F-10：当前不在生产调用链，保留为 P2 follow-up。
- 无新增 P0/P1 finding。
- **结论: PASS**

### 4.1 Round 3: CTP 回调线程模型复核

- 用户确认 CTP `OnRtnDepthMarketData` 行情回调为单线程串行到达；`MdApi` 也在同一回调临界区内调用 Dispatcher。
- 删除按“多个行情回调并发乱序”假设设计的跨窗口重排逻辑，保留行情线程与定时聚合线程之间的必要同步。
- 串行流若出现事件时间倒退，按上游数据异常拒绝 Tick 并 fail-closed，不尝试静默重排。
- 将旧的并发 ingress 测试改为串行 CTP ingress 顺序测试。

本轮质量复审额外发现 2 个有效 P1：

1. `snapshotClosedWindows` 复制 key 后释放 `publicationLock`，随后读取普通 `HashMap tickWindows`，可能与行情线程新增其他 symbol 并发。
2. `lastAcceptedTicks`、`symbolLocks` 按 `(tradingDay, symbol)` 保存，但完成的历史交易日没有回收，长期运行会增长。

### 4.2 Round 4: 最终修复与双复审

- 快照期间持有 `publicationLock`，只在临界区复制窗口数据；Bar 构建和持久化仍在锁外执行。
- 交易日切换以及旧窗口 commit/discard 后，仅当该历史交易日不存在待汇总窗口时，回收 `lastAcceptedTicks` 和 `symbolLocks`。
- 新增交易日切换状态回收测试。
- 两位 reviewer 最终定向复审均为 **PASS**，新增 P0=0、P1=0。

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-1 | robustness | P0 | keep/fixed | `invokeStrategyBatch` 原失败路径确实继续执行 onBatch |
| F-2 | robustness | P0 | keep/fixed | 中金所官方合约表明确最后交易日 11:30 收盘 |
| F-3 | contract | P1 | keep/fixed | readiness 值原先无读取调用 |
| F-4 | performance | P1 | keep/fixed | semaphore 原按一个 Runnable 获取一个 permit |
| F-5 | contract | P1 | keep/fixed | App 原 catch 后继续 replay |
| F-6 | performance | P1 | keep/fixed | 原循环每分钟复制并分组全部 symbol Bar |
| F-7 | standards | P1 | keep/fixed | Lombok 全参构造器包含所有实例字段 |
| F-8 | robustness | P1 | keep/fixed | 原规则对未知 exchange/product 返回默认时间 |
| F-9 | standards | P2 | keep/fixed | 全局状态使流级集合没有独立语义 |
| F-10 | performance | P2 | follow-up | 当前 `rg` 无生产调用，真实内容读取优先保证正确性 |
| F-11 | standards | P2 | keep/fixed | 原回测日志无 strategy 字段 |

---

## 6. 总体结论: PASS

全部 P0/P1 已修复并通过最终双 reviewer 定向复审；CTP 行情入口按单线程串行契约实现，跨线程同步仅覆盖行情接收与定时聚合。Java 22 全量测试为 101 tests、0 failures、0 errors、0 skipped。

---

## 7. 正式问题

### P0（必须修复）

无，F-1、F-2 已修复。

### P1（应该修复）

无，F-3 至 F-8 以及 Round 3 的快照数据竞争、历史交易日状态增长均已修复。

### P2（建议改进）

#### P2-1: 日级恢复元数据 manifest
- **维度**: performance
- **位置**: `MinuteBarStore.java:latestStoredMinute`
- **问题**: 若未来重新用于恢复，会在同步区全量读取批次。
- **证据**: 当前实现通过 `readBatch` 获取真实最大分钟。
- **建议**: 批次提交时维护带 checksum 的日级 max-minute manifest，并在恢复时校验。

---

## 8. Follow-up Items

| ID | 内容 | 优先级 | 建议处理时机 |
|----|------|--------|-------------|
| F-10 | 增加带校验的日级恢复 manifest，避免未来重复全量扫描 | P2 | WAL 文件规模显著增长或重新启用快速恢复水位时 |

---

## 9. Review Summary

- **Review 轮次**: 4 轮（初审、定向复审、CTP 线程模型纠偏、最终双复审）
- **P0 修复**: 2 项
- **P1 修复**: 8 项
- **P2 keep**: 1 项
- **Follow-up**: 1 项
- **验证**: Java 22，101 tests，0 failures/errors/skipped，compile 与 `git diff --check` 通过
- **最终结论**: PASS
