# Task 5 Code Review Report: 实盘行情与 Bar 管线加固

> **Review Date**: 2026-07-16
> **Task**: Task 5 — 实盘行情与 Bar 管线加固
> **Scope**: valiant，约 25 个代码/测试/构建文件，约 +5492/-867 行
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `Dispatcher.java`、`MinuteBarStore.java` — 事件时间窗口、WAL、跨日恢复、FIFO、checkpoint、健康与开仓屏障。
2. `MdApi.java`、`TdApi.java`、`RequestUtils.java` — 连接代次、订阅/退订关联、Future 全路径完成、原生报单最终门禁。
3. `Tick.java`、`Bar.java`、`Strategy.java` — 严格解析、防御性快照和至少一次幂等契约。
4. `App.java`、`AutoScheduler.java`、`RenkoDispatcher.java`、`WebServer.java` — 生命周期、优雅排空和安全 HTTP 边界。
5. `Action.java`、`FileUtils.java`、`PostUtils.java` — fail-closed 开仓、严格文件读取和通知异常隔离。
6. `pom.xml`、8 个测试类 — 可重复构建及正常、边界、异常、并发、恢复测试。

### 关联文档

- Spec: `spec.md` §2–3（目标、功能性与非功能性需求）
- Tasks: `tasks.md` Task 5（5 个子任务、9 个代码验收标准）

### 关键设计决策（如有用户确认）

1. 分钟 Bar 使用批次 WAL 作为权威数据，CSV 仅保留兼容读取。
2. Strategy 回调采用单 Strategy 有界 FIFO；Bar 先落盘再回调。
3. 崩溃恢复采用至少一次语义，Strategy 按 `tradingDay + symbol + type + time` 幂等。
4. 恢复完成、行情新鲜且已有完整分钟 Bar 后才允许开仓；平仓、撤单保持可用。
5. 交易 HTTP 默认关闭；启用时只允许 loopback、强认证和防重放请求。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

**F-01** (P1) — 共享 executor 拒绝和无界待处理 Tick 会造成丢事件或内存增长
- **位置**: `Dispatcher.java`
- **问题**: 原实现没有按 Strategy 的独立容量与全局 Tick 水位。
- **证据**: 多 Strategy 共用任务队列，拒绝发生时无法回滚已记录 Tick。

### 2.2 健壮性类 (Robustness)

**F-02** (P0) — Bar 屏障不在 Strategy FIFO 的真实位置
- **位置**: `Dispatcher.java`
- **问题**: 下一分钟 Tick 可能先于上一分钟 Bar 回调。
- **证据**: 存储 Future 与回调任务分离排队。

**F-03** (P0) — WAL 缺少强原子 rename、目录 fsync 与完整校验
- **位置**: `MinuteBarStore.java`
- **问题**: 崩溃可能留下半提交记录或静默降级。
- **证据**: 初版存在非原子 fallback，且未校验文件名/正文 CRC。

**F-04** (P1) — 累计量回退和交易日窗口隔离不足
- **位置**: `Dispatcher.java`
- **问题**: 重启基线、同时间戳回退和跨交易日 symbol 状态可能污染 Bar。
- **证据**: 仅使用 symbol 作为部分状态键。

### 2.3 工程规范类 (Standards)

**F-05** (P1) — 构建依赖版本不一致且 annotation processor 未固定
- **位置**: `pom.xml`
- **问题**: clean build 在当前 JDK 上不稳定。
- **证据**: POI 组件版本分裂、Lombok processor 隐式发现。

### 2.4 契约破坏类 (Contract)

**F-06** (P0) — 最终原生报单调用可绕过或竞态越过行情门禁
- **位置**: `Action.java`、`TdApi.java`、`MdApi.java`
- **问题**: Action 前置检查后，断线/存储降级可在原生提交前发生。
- **证据**: 检查与 `ReqOrderInsert` 不在同一线性化边界。

### 2.5 需求/设计符合度类 (Spec Compliance)

**F-07** (P0) — 高级别 Bar 崩溃后可能永久缺失
- **位置**: `Dispatcher.java`
- **问题**: 初版仅做内存去重，没有持久化投递位点和重放。
- **证据**: 回调前崩溃后无法判断未确认窗口。

---

## 3. Round 1 Fixes（如有修复）

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-01 | P1 | 背压与拒绝 | 每 Strategy 有界 `SerialExecutor`、全局 Tick 上限、拒绝前预留容量 | 并发模型考虑不足 |
| F-02 | P0 | FIFO 屏障错位 | 在每个 mailbox 原位插入持久化 barrier | 设计考虑不足 |
| F-03 | P0 | WAL 耐久性不足 | 批次 CRC、强制 `ATOMIC_MOVE`、文件和目录 fsync、严格加载 | 持久化语义遗漏 |
| F-04 | P1 | 累计量/交易日污染 | `(tradingDay,symbol)` 窗口、恢复基线、前后 Tick 回退校验 | 边界遗漏 |
| F-05 | P1 | clean build 不稳定 | 固定 Java release、Lombok、POI、Surefire 与 processor | 构建治理遗漏 |
| F-06 | P0 | 开仓竞态 | MD 连接锁 + Dispatcher publication/health 锁 + TdApi 原生调用二次门禁 | 契约边界不足 |
| F-07 | P0 | 高级别 Bar 缺失 | 每类型/交易日 checkpoint，所有 Strategy 成功后推进，崩溃后至少一次重放 | 恢复设计不足 |

---

## 4. Round 2–5: Re-review

- **Round 2**：修复恢复累计量、连接 epoch、API 释放等待、坏订阅隔离和目录 fsync；仍发现跨日重放与恢复期间 READY 风险。
- **Round 3**：增加 WAL 交易日扫描、恢复 manifest、逐分钟同步重放、历史日内存释放、日 Bar readiness marker；交易 HTTP 改为默认关闭与安全启用。
- **Round 4**：修复 Web 请求体/重载路由/时间转换、启动失败清理、退订固定 ID、启动部分分钟识别。
- **Round 5**：退订超时进入 sticky DEGRADED 并要求新连接 epoch；恢复完成时刻成为部分分钟基准。
- **最终 reviewer 结论**：correctness-reviewer `PASS P0=0 P1=0`；quality-reviewer `PASS P0=0 P1=0`。
- **结论: PASS**

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-01 | performance | P1 | keep/fixed | 有界 mailbox、预留容量、健康水位和测试 |
| F-02 | contract | P0 | keep/fixed | 持久化 barrier 位于 Strategy FIFO 原位 |
| F-03 | robustness | P0 | keep/fixed | CRC、原子 rename、fsync、损坏测试 |
| F-04 | robustness | P1 | keep/fixed | 交易日键、恢复基线、回退拒绝测试 |
| F-05 | standards | P1 | keep/fixed | `mvn clean test` 可重复通过 |
| F-06 | contract | P0 | keep/fixed | 最终提交锁和 fail-closed 状态机 |
| F-07 | spec-compl | P0 | keep/fixed | 跨日发现、位点、同步重放和幂等契约 |

---

## 6. 总体结论: PASS

所有代码级 P0/P1 已修复；最终 clean test 与定向复核通过。

---

## 7. 正式问题

### P0（必须修复）

无。

### P1（应该修复）

无。

### P2（建议改进）

无必须随本 Task 修改的代码项；构建期仅保留第三方 Lombok/Fastjson 在 JDK 25 上的 `Unsafe` 移除预警。

---

## 8. Follow-up Items

| ID | 内容 | 优先级 | 建议处理时机 |
|----|------|--------|-------------|
| FU-01 | 独立行情源 golden-bar 对账 | 上线门禁 | SimNow/影子运行前 |
| FU-02 | 24–72 小时长稳、断网和磁盘故障演练 | 上线门禁 | 真实资金前 |
| FU-03 | 至少 5 个完整交易日 SimNow/影子运行 | 上线门禁 | 真实资金前 |
| FU-04 | 后续升级 Fastjson/Lombok，消除 JDK 25 `Unsafe` 预警 | P2 | 依赖升级窗口 |

---

## 9. Review Summary

- **Review 轮次**: 5 轮（多批 candidate findings → 全部 P0/P1 修复 → 最终双 reviewer PASS）
- **P0 修复**: 10+ 项
- **P1 修复**: 15+ 项
- **P2 keep**: 1 项依赖预警
- **Follow-up**: 4 项
- **最终结论**: PASS
