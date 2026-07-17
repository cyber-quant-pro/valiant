# Task 5 Code Review Report: 默认 system resource 配置入口

> **Review Date**: 2026-07-17
> **Task**: Task 5 — 增加默认 system resource 配置帮助入口
> **Scope**: Valiant + SAR，5 个实现/测试文件；工作树包含前序未提交改动，无法从 HEAD 独立统计 Task 5 行数
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `valiant/App.java` — 增加默认 system resource 帮助入口，并处理不可恢复的配置缺失。
2. `valiant/AppManagementLifecycleTest.java` — 验证模板和外置配置同时缺失时 fail-fast。
3. `sar/Main.java` — 使用 `App.useConfig("sar")`。
4. `sar/AppConfigBootstrapTest.java` — 验证真实 Management HTTP PUT 后重启读取外置配置。
5. `spec.md` / `tasks.md` — 同步帮助入口契约和 Task 5 状态。

### 关联文档

- Spec: `spec.md` §3.1、§4.3（配置入口与启动流程）
- Tasks: `tasks.md` Task 5（3 个子任务、5 个验收标准）

### 关键设计决策（如有用户确认）

1. 默认资源名固定为 `appConfig.json`，由 `ClassLoader.getSystemResource` 获取。
2. JAR 模板只初始化缺失的外置文件；已有外置文件不得被覆盖，否则 Web API 修改无法跨重启生效。
3. 策略启动与 Management Web API 共同使用 ConfigStore 外置文件作为唯一事实源。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

无。

### 2.2 健壮性类 (Robustness)

**F-1** (P1) — 模板和外置文件同时缺失时进入不可修复的空配置状态
- **位置**: `App.java:139`、`App.java:183`
- **问题**: 初始化异常被保存为健康错误，但没有当前版本可供 Management PUT 使用，进程无法恢复。
- **证据**: `ConfigStore.save()` 要求已有当前文件和 If-Match 版本；缺少两者时无法首次修复。

### 2.3 工程规范类 (Standards)

无。

### 2.4 契约破坏类 (Contract)

无。

### 2.5 需求/设计符合度类 (Spec Compliance)

**F-2** (P2) — 回归测试没有真实经过 Management HTTP PUT
- **位置**: `sar/AppConfigBootstrapTest.java:53`
- **问题**: 直接调用 ConfigStore 只能验证文件读取，不能覆盖 Management 请求契约和写入调用链。
- **证据**: 测试未经过 Bearer、timestamp、idempotency 和 If-Match 处理。

---

## 3. Round 1 Fixes

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-1 | P1 | 缺少模板和外置文件时无法恢复 | `currentVersion()` 同样不可用时重抛原初始化异常，并增加 fail-fast 测试 | 设计考虑不足 |
| F-2 | P2 | 未覆盖真实 Management PUT | 启动真实 ManagementWebApi/WebApiServer，HTTP PUT 后重新调用默认入口 | 执行遗漏 |

---

## 4. Round 2: Re-review

- **F-1**：已关闭；无当前文件时 fail-fast，已有损坏文件时仍可用原始 SHA 通过 Management 修复。
- **F-2**：已关闭；真实 HTTP PUT 覆盖鉴权、时间戳、幂等键、If-Match 和重启读取。
- **无新增 finding**。
- **结论: PASS**。

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|---------|
| F-1 | robustness | P1 | keep / 已修复 | `App.java:183` 仅在当前文件不可读时重抛；损坏 JSON 仍可由 `currentVersion()` 计算 SHA |
| F-2 | spec-compliance | P2 | keep / 已修复 | `AppConfigBootstrapTest.java:65-88` 已走真实 Management HTTP PUT 和再次启动 |

---

## 6. 总体结论: PASS

所有 P1/P2 已修复，默认入口与外置配置事实源契约一致。

---

## 7. 正式问题

### P0（必须修复）

无。

### P1（应该修复）

无。

### P2（建议改进）

无。

---

## 8. Follow-up Items

无。

---

## 9. Review Summary

- **Review 轮次**: 2 轮（Round 1 2 项 candidate finding → 修复 2 项 → Round 2 PASS）
- **P0 修复**: 0 项
- **P1 修复**: 1 项
- **P2 keep**: 0 项
- **Follow-up**: 0 项
- **最终结论**: PASS

### 测试结果

- Valiant `mvn -q test`：73 tests，0 failures，0 errors。
- Valiant `mvn -q -DskipTests install`：PASS。
- SAR `mvn -q -Dmaven.compiler.proc=full -Dmaven.compiler.release=22 test`：3 tests，0 failures，0 errors。
- 格式化检查：Task 5 变动行及新增测试文件 PASS。
- `git diff --check`：两个仓库均 PASS。
