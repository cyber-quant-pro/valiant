# Task 7 Code Review Report: 移除 CTP 回调中的同步 webhook

> **Review Date**: 2026-07-17
> **Task**: Task 7 — 移除 CTP 回调中的同步 webhook
> **Scope**: valiant，3 个代码文件
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `TdApi.java` — 将报单失败通知投递到 TD API 自有的有界串行执行器，并闭环销毁。
2. `PostUtils.java` — webhook HTTP 调用增加 5 秒总超时。
3. `TdApiNotificationTest.java` — 通过真实 `OnErrRtnOrderInsert` 接线验证慢 webhook 不阻塞 CTP 回调。

### 关联文档

- Spec: `spec.md` §3.1、§3.2（CTP 回调不得同步执行 webhook）
- Tasks: `tasks.md` Task 7（3 个子任务、5 个验收标准）

### 关键设计决策

1. 同一个 CTP API 实例的全部 SPI 回调单线程串行，网络通知不得在该线程执行。
2. 通知使用单线程保持顺序，队列固定容量 100，拒绝立即返回并记录队列深度。
3. 执行器由 `TdApi` 所有；正常关闭失败时强制中断并再次有界等待，仍未终止则令销毁失败。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

**F-4** (P2) — 通知队列缺少完整运行时指标
- **位置**: `TdApi.java:enqueueOrderFailureNotification`
- **问题**: 当前拒绝日志包含队列深度，但没有持续 P99 延迟指标。
- **证据**: 项目尚未建立统一 metrics 后端，本次范围只提供有界队列和拒绝可观测性。

### 2.2 健壮性类 (Robustness)

**F-1** (P1) — 强制关闭后未再次确认执行器终止
- **位置**: `TdApi.java:shutdownOrderNotificationExecutor`
- **问题**: 首次等待超时后仅调用 `shutdownNow()`，同步 OkHttp 调用可能越过 `destroy()` 返回。
- **证据**: `shutdownNow()` 只尝试中断，原实现没有第二次 `awaitTermination` 或失败状态。

### 2.3 工程规范类 (Standards)

**F-3** (P2) — 强制关闭和队列饱和缺少专项故障注入
- **位置**: `TdApiNotificationTest.java`
- **问题**: 当前核心测试覆盖慢 webhook 非阻塞和正常终止，未单独覆盖容量 100 饱和及二次等待超时。
- **证据**: 测试在销毁前释放本地 HTTP 响应。

### 2.4 契约破坏类 (Contract)

**F-2** (P1) — 非阻塞测试绕过真实 CTP 回调接线
- **位置**: `TdApiNotificationTest.java:slowWebhookDoesNotBlockCtpCallbackSubmission`
- **问题**: 初版测试直接调用内部入队方法，未来回调恢复同步 webhook 时测试仍可能通过。
- **证据**: 初版测试没有调用 `OnErrRtnOrderInsert`。

### 2.5 需求/设计符合度类 (Spec Compliance)

无。

---

## 3. Round 1 Fixes

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-1 | P1 | 强制关闭后未确认终止 | `shutdownNow()` 后再次等待 6 秒，仍不终止则销毁失败 | 生命周期边界考虑不足 |
| F-2 | P1 | 测试绕过真实回调 | 无 native 库环境下构造 CTP DTO stub，反射调用真实 `OnErrRtnOrderInsert` | 测试接线覆盖遗漏 |

---

## 4. Round 2: Re-review

- F-1：两位 reviewer 确认执行器终止或明确失败的生命周期契约闭环。
- F-2：两位 reviewer 确认测试已经过真实 CTP 回调方法。
- 无新增 P0/P1 finding。
- **结论: PASS**

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-1 | robustness | P1 | keep/fixed | `TdApi.destroy()` 原先可能在通知线程仍运行时返回 |
| F-2 | contract | P1 | keep/fixed | 初版测试未调用 `OnErrRtnOrderInsert`，不能保护关键接线 |
| F-3 | standards | P2 | follow-up | 核心非阻塞、HTTP 超时和终止状态已覆盖，容量故障注入可独立补充 |
| F-4 | performance | P2 | follow-up | 当前拒绝日志已有 queueDepth，完整 P99 需统一 metrics 能力 |

---

## 6. 总体结论: PASS

同步 webhook 已移出 CTP 回调，执行器生命周期闭环，Round 2 双 reviewer 未发现 P0/P1。

---

## 7. 正式问题

### P0（必须修复）

无。

### P1（应该修复）

无，F-1、F-2 已修复。

### P2（建议改进）

#### P2-1: 扩展通知队列故障注入和指标
- **维度**: performance / standards
- **位置**: `TdApiNotificationTest.java`、管理指标模块
- **问题**: 尚未单独验证队列容量饱和和二次等待超时，也没有持续 P99 指标。
- **证据**: 当前测试聚焦真实回调在慢 webhook 下快速返回。
- **建议**: 在统一 metrics 能力建立时增加队列深度、拒绝计数和通知延迟直方图，并补充容量故障注入。

---

## 8. Follow-up Items

| ID | 内容 | 优先级 | 建议处理时机 |
|----|------|--------|-------------|
| F-3/F-4 | 增加通知队列饱和/强制关闭测试及统一 P99 指标 | P2 | 建立统一 metrics 或执行长稳故障演练时 |

---

## 9. Review Summary

- **Review 轮次**: 2 轮（Round 1 4 项 candidate finding → 修复 2 项 P1 → Round 2 PASS）
- **P0 修复**: 0 项
- **P1 修复**: 2 项
- **P2 keep**: 2 项
- **Follow-up**: 1 项
- **测试验证**: Java 22 专项测试通过；全量 102 tests，0 failures/errors/skipped；compile 与 `git diff --check` 通过
- **最终结论**: PASS
