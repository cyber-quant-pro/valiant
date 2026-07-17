# Task 4 Code Review Report: Valiant 日志标准化

> **Review Date**: 2026-07-17
> **Task**: Task 4 — 统一 SAR 日志配置并完成集成验证
> **Scope**: `valiant` + `sar`，40 个文件，+2092/-294 行
> **Reviewers**: 2 并行 reviewer（correctness-reviewer + quality-reviewer）

---

## 1. Review Scope

### 改动文件清单

1. `logging/*`、`logback-valiant.xml` — 结构化上下文、稳定事件、审计入口和共享输出模板。
2. `ManagementWebApi.java`、`LogFileService.java` — 日志查询/下载/SSE 与配置审计。
3. `WebApi*.java`、`TradingWebApi.java` — HTTP requestId、访问日志、MDC 与长连接清理。
4. `App.java`、`TdApi.java`、`MdApi.java`、`RequestUtils.java` — 生命周期、CTP 和交易安全日志。
5. `Dispatcher.java`、`RenkoDispatcher.java`、`AutoScheduler.java` — 异步任务 MDC 传播。
6. `Action.java`、`Contract.java`、`Order.java`、`Trade.java`、旧日志工具 — 移除对象全量输出。
7. Valiant/SAR Maven、Logback、SAR Strategy、PRD — 依赖边界、实例目录和文档。
8. 日志、Management 和 SAR 测试 — 单元、集成、安全及并发回归。

### 关联文档

- Spec: `spec.md` §2～6（目标、需求、设计、测试与验收）
- Tasks: `tasks.md` Task 1～4（15 个子任务、20 个验收项）

### 关键设计决策

1. Valiant 只依赖 SLF4J API，由策略应用提供 Logback 实现。
2. 日志位于 `~/.valiant/instance/${appName}/log/`，普通日志 4GB、审计日志 1GB。
3. Management 日志接口复用 Bearer Token；SSE 单实例只允许一个流且最长 30 分钟。
4. CTP DTO 不做通用反射脱敏，只记录白名单摘要。

---

## 2. Round 1: Findings

### 2.1 性能类 (Performance)

**F-8** (P1) — SSE 慢客户端可长期阻塞管理线程
- **位置**: `ManagementWebApi.java:267`
- **问题**: 响应写阻塞时仅靠循环 deadline 无法退出，停服也没有 API 资源清理钩子。
- **证据**: 原实现直接在 handler 线程持续写 `OutputStream`，没有独立 watchdog。

### 2.2 健壮性类 (Robustness)

**F-6** (P1) — 日志校验与重新打开存在 TOCTOU
- **位置**: `LogFileService.java:87`
- **问题**: 路径检查后用普通路径重新打开，攻击者可在窗口内替换为符号链接。
- **证据**: tail、download、SSE 分别在检查完成后重新打开路径。

**F-7** (P1) — SSE 日志轮转后继续跟随旧 inode
- **位置**: `ManagementWebApi.java:296`
- **问题**: rename 后新 `application.log` 不会进入已有流。
- **证据**: 原实现持有单个 `RandomAccessFile`，只处理同一文件截断。

**F-10** (P1) — 配置异常缺少安全堆栈
- **位置**: `ManagementWebApi.java:424`
- **问题**: ConfigStore 错误只记录类型，commit-uncertain 未记录异常；直接输出 cause 又可能泄漏配置正文。
- **证据**: 错误日志没有 Throwable 参数。

### 2.3 工程规范类 (Standards)

**F-3** (P1) — CTP 敏感日志与 SSE 生命周期测试不足
- **位置**: `SensitiveLoggingPolicyTest.java:17`、`ManagementWebApiTest.java:128`
- **问题**: 缺少 DTO 序列化策略、断连、超时与轮转回归保护。
- **证据**: 第一版仅覆盖列表、tail、下载和路径穿越。

**F-4** (P2) — SAR app/instance 标签为静态配置
- **位置**: `sar/src/main/resources/logback.xml:4`
- **问题**: 多实例运行时无法优先呈现 MDC 中的实际应用和实例值。
- **证据**: 原 pattern 直接拼接固定 `${APP_NAME}`。

**F-5** (P1) — 异步池和 JNI 回调丢失基础 MDC
- **位置**: `LoggingContext.java:61`、`MdApi.java:705`、`TdApi.java:393`
- **问题**: MDC 是 ThreadLocal，交易日更新只影响调用线程。
- **证据**: Web、Dispatcher、Scheduler 和 CTP native callback 线程没有统一传播/激活机制。

### 2.4 契约破坏类 (Contract)

**F-1** (P1) — 审计写入发生在成功响应之后
- **位置**: `ManagementWebApi.java:464`
- **问题**: 配置审计和交易 HTTP 审计可能在响应 I/O 完成后才执行。
- **证据**: 第一版先 `sendCached` 再记录审计事件。

**F-2** (P1) — 交易审计仅覆盖 HTTP 包装层
- **位置**: `TdApi.java:247`、`TdApi.java:276`
- **问题**: 非 HTTP 调用会绕过下单/撤单审计。
- **证据**: 第一版交易审计位于 `TradingWebApi`。

### 2.5 需求/设计符合度类 (Spec Compliance)

**F-9** (P1) — 两个归档 appender 各 5GB，合计超过 5GB
- **位置**: `logback-valiant.xml:14`、`logback-valiant.xml:35`
- **问题**: 单实例实际容量可达 10GB，不符合 Spec §3.2。
- **证据**: application 与 audit 的 `totalSizeCap` 均为 5GB。

---

## 3. Round 1 Fixes

| ID | 优先级 | 问题 | 修复方式 | 犯错原因 |
|----|--------|------|----------|----------|
| F-1 | P1 | 审计晚于响应 | 配置审计移到响应前，交易审计移入 TdApi | 执行遗漏 |
| F-2 | P1 | 交易审计入口不完整 | 在 native 返回码为 0 后记录下单/撤单受理 | 设计考虑不足 |
| F-3 | P1 | 回归测试不足 | 增加敏感源码策略、SSE 轮转/断连/超时/冲突测试 | 执行遗漏 |
| F-4 | P2 | 标签静态 | pattern 改为 MDC 优先、属性回退 | 设计考虑不足 |
| F-5 | P1 | 异步 MDC 丢失 | 增加 `wrap`/`activateBase` 并接入线程池和 JNI callback | 设计考虑不足 |
| F-6 | P1 | TOCTOU | 使用 SecureDirectoryStream + NOFOLLOW_LINKS 相对原子打开 | 设计考虑不足 |
| F-7 | P1 | 轮转断流 | 用 fileKey 识别替换，先开新句柄再关闭旧句柄 | 设计考虑不足 |
| F-8 | P1 | SSE 阻塞/停服泄漏 | watchdog 硬超时、Server stopping hook、单流槽位 | 设计考虑不足 |
| F-9 | P1 | 总容量 10GB | application 4GB + audit 1GB | Spec 理解偏差 |
| F-10 | P1 | 安全堆栈缺失 | 记录保留原始调用栈但移除 message/cause 的诊断异常 | 设计考虑不足 |

---

## 4. Round 2 / Round 3: Re-review

- **F-1～F-10**：correctness reviewer 定向核验全部通过。
- **F-11** (P1)：Round 2 发现 `permit.complete` 早于审计，可能使并发幂等重试先收到 200。
- **F-11 修复**：`AuditLog.info` 移到 `permit.complete` 前，并增加阻塞审计 appender 并发测试。
- **Round 3**：quality reviewer 定向复审 F-11，结论 PASS。
- **无剩余 P0/P1 finding**。
- **结论: PASS**

---

## 5. 裁决明细

| ID | 维度 | 原始优先级 | 最终处置 | 裁决依据 |
|----|------|-----------|---------|----------|
| F-1 | contract | P1 | keep/fixed | 成功响应前必须完成同步审计 |
| F-2 | contract | P1 | keep/fixed | 所有真实交易入口均需审计 |
| F-3 | standards | P1 | keep/fixed | Spec §5 与 reviewer 要求 |
| F-4 | standards | P2 | keep/fixed | 多应用实例标签必须准确 |
| F-5 | standards | P1 | keep/fixed | MDC ThreadLocal 跨线程契约 |
| F-6 | robustness | P1 | keep/fixed | 符号链接竞态可越权读取 |
| F-7 | robustness | P1 | keep/fixed | 轮转后实时流必须继续 |
| F-8 | performance | P1 | keep/fixed | 超时/停服必须释放线程和句柄 |
| F-9 | spec-compl | P1 | keep/fixed | Spec §3.2 单实例 5GB |
| F-10 | robustness | P1 | keep/fixed | 兼顾排障堆栈与配置保密 |
| F-11 | contract | P1 | keep/fixed | 并发重试同样不得越过审计边界 |

---

## 6. 总体结论: PASS

两位 reviewer 均已通过最终定向复审，所有 P1 与 P2 已修复，无遗留阻塞问题。

---

## 7. 正式问题

### P0（必须修复）

无。

### P1（应该修复）

无；F-1～F-3、F-5～F-11 均已修复并复审通过。

### P2（建议改进）

无；F-4 已一并修复。

---

## 8. Follow-up Items

无。

---

## 9. Review Summary

- **Review 轮次**: 3 轮（Round 1 10 项 → Round 2 新增 1 项 → Round 3 PASS）
- **P0 修复**: 0 项
- **P1 修复**: 10 项
- **P2 keep**: 0 项（1 项已修复）
- **Follow-up**: 0 项
- **最终结论**: PASS
