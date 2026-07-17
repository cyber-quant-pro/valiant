# Task 5 Code Review Report: 统一剩余日志事件常量

> **Review Date**: 2026-07-17
> **Task**: Task 5 — 统一剩余日志事件常量
> **Scope**: `valiant` + `sar`，14 个代码文件；工作区叠加 Task 1～4，无法独立统计行数
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `LogEvents.java` — 补充 8 个稳定事件常量。
2. `App.java`、`Dispatcher.java`、`RenkoDispatcher.java` — 统一策略、回测和行情事件。
3. `Contract.java`、`Order.java`、`Trade.java` — 统一模型解析失败事件。
4. `LogUtils.java`、`RequestUtils.java` — 统一兼容日志和 CTP orphan response 事件。
5. `ManagementWebApi.java` — 统一日志流关闭事件。
6. SAR `SarStrategy.java` — 使用 Valiant 公共策略事件常量。
7. `ManagementWebApiTest.java` — 测试断言引用统一常量。
8. `SensitiveLoggingPolicyTest.java`、SAR `LoggingConfigurationTest.java` — 增加事件字面量回归扫描。

### 关联文档

- Spec: `spec.md` §3.1.2、§4.1、§5
- Tasks: `tasks.md` Task 5（3 个子任务、4 个验收标准）

### 关键设计决策

1. 框架、模型、CTP 和通用策略事件统一由 Valiant `LogEvents` 管理。
2. SAR 复用公共事件契约，不创建重复的应用级事件类。
3. 生产源码禁止 `event=具体值`，允许 `event={}` 与 `LogEvents.*` 组合。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

无。

### 2.2 健壮性类 (Robustness)

无。correctness reviewer 已核验事件值、SLF4J 占位符数量和 Throwable 位置均正确。

### 2.3 工程规范类 (Standards)

**F-1** (P1) — 缺少事件字面量回归扫描
- **位置**: `SensitiveLoggingPolicyTest.java`、SAR `LoggingConfigurationTest.java`
- **问题**: 第一版已清理现有硬编码，但自动化测试无法阻止后续再次直接写入 `event=xxx`。
- **证据**: 原测试只覆盖 CTP JSON 序列化和两个具体日志断言，没有扫描生产源码。

### 2.4 契约破坏类 (Contract)

无。

### 2.5 需求/设计符合度类 (Spec Compliance)

无。

---

## 3. Round 1 Fixes

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-1 | P1 | 缺少硬编码回归扫描 | 两仓库分别递归扫描 `src/main/java/**/*.java` | 执行遗漏 |

---

## 4. Round 2: Re-review

- **F-1**：两个仓库均覆盖全部生产 Java 文件，正则捕获具体事件值且不误报 `event={}`。
- **无新增 finding**。
- **结论: PASS**

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|----------|
| F-1 | standards | P1 | keep/fixed | Task 5 要求长期禁止事件名硬编码，必须由测试持续约束 |

---

## 6. 总体结论: PASS

正确性 reviewer 首轮 PASS；质量 reviewer 的唯一 P1 已修复并在第二轮复审通过。

---

## 7. 正式问题

### P0（必须修复）

无。

### P1（应该修复）

无；F-1 已修复并复审通过。

### P2（建议改进）

无。

---

## 8. Follow-up Items

无。

---

## 9. Review Summary

- **Review 轮次**: 2 轮（Round 1 1 项 candidate finding → 修复 1 项 → Round 2 PASS）
- **P0 修复**: 0 项
- **P1 修复**: 1 项
- **P2 keep**: 0 项
- **Follow-up**: 0 项
- **最终结论**: PASS

### 验证结果

- Valiant 全量测试：85 个测试通过，0 failures，0 errors，0 skipped。
- SAR 全量打包：6 个测试通过，0 failures，0 errors，0 skipped。
- 两仓库生产源码硬编码扫描：0 个 `event=具体值`。
- 两仓库 Java 变动行格式检查与 `git diff --check`：通过。
