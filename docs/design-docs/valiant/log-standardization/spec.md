# Valiant 日志标准化规格

> Status: Implemented（2026-07-17，全量测试与 Task 1～5 Code Review PASS）

## 1. 背景

### 1.1 问题描述

Valiant 当前只定义日志调用，输出格式、目录和滚动策略由策略应用自行配置。SAR 使用 DEBUG 根级别，
CTP 登录、认证、账户和回调对象存在被完整序列化到日志的风险；日志也缺少应用、实例、请求和稳定事件字段，
HTTP 操作、配置变更与交易回调难以关联。异步日志队列较小，热路径中的 eager JSON 序列化还会增加交易线程负担。

### 1.2 实施前现状分析

- Valiant 直接依赖 Logback 实现，但不提供统一运行配置。
- SAR 日志写入 `~/.valiant/log`，应用名写死，根级别为 DEBUG，总容量上限 100GB。
- ManagementWebApi 已提供 requestId 响应，但没有 MDC 和统一访问日志。
- TradingWebApi 没有在完整调用链中传播 requestId。
- ManagementWebApi 已有配置与健康接口，可作为日志查看接口的承载边界。

### 1.3 主要使用场景

- 运维人员通过 `journalctl` 或实例日志文件查看应用启动、CTP 连接和交易错误。
- 策略管理器通过 ManagementWebApi 列出、tail、下载并实时查看当前实例日志。
- 开发人员按 `event`、`requestId`、`orderRef` 等字段检索一次操作的完整链路。

## 2. 目标

- 敏感凭证、完整账户资金和银行对象不得进入日志。
- 所有策略实例使用 `~/.valiant/instance/${appName}/log/` 目录。
- 日志采用人类可读、可稳定检索的 `key=value` 文本格式。
- HTTP 请求具备 requestId、方法、路径、状态和耗时访问日志。
- 配置变更和关键交易操作进入独立审计日志。
- Valiant 只依赖 SLF4J 门面，策略应用选择日志实现。
- 管理接口安全地提供文件列表、tail、下载和 SSE 实时流。

### 2.1 非目标

- 不引入数据库、ELK、OpenTelemetry 或外部日志服务。
- 不记录 HTTP 请求体、响应体、Token、密码或完整 appConfig。
- 不保证普通异步应用日志在进程崩溃时零丢失；审计日志独立同步写入。

## 3. 需求

### 3.1 功能性需求

1. 提供可自动恢复的 MDC 作用域，字段至少包括 app、instance、requestId、tradingDay。
2. 定义稳定事件名称和审计日志入口。
3. TradingWebApi 与 ManagementWebApi 对每个请求记录完成访问日志，错误记录堆栈和安全上下文。
4. 移除 CTP 原始敏感 DTO 日志，DEBUG 数据必须延迟序列化且经过安全摘要。
5. 提供以下无版本路径接口：
   - `GET /management/logs/files`
   - `GET /management/logs/tail?file=application.log&lines=200`
   - `GET /management/logs/download?file=...`
   - `GET /management/logs/stream?file=application.log`
6. 日志接口沿用 Management Bearer Token，只允许读取当前实例日志目录中的普通文件，拒绝路径穿越和符号链接。
7. SAR 显式依赖 Logback，并使用统一 INFO、滚动压缩、容量限制和审计输出配置。

### 3.2 非功能性需求

- tail 最多返回 5000 行，最多扫描文件尾部 4 MiB，避免读取完整大文件。
- SSE 每个连接使用有界持续时间和心跳，客户端断开后及时释放线程与文件句柄。
- 普通文件日志使用非阻塞异步队列；审计日志同步写入。
- 保留至少 30 天，单实例归档总容量默认不超过 5GB。
- 原有 8 个 Management 配置/健康接口和 `/action` 行为保持兼容。

## 4. 设计方案

### 4.1 组件

- `LoggingContext`：MDC 作用域和应用级基础字段。
- `LogEvents`：稳定事件名称常量。
- `AuditLog`：名为 `VALIANT_AUDIT` 的专用 SLF4J Logger。
- `LogFileService`：实例日志目录解析、文件校验、列表、tail、下载和实时跟随。
- `ManagementWebApi`：鉴权、请求上下文、访问日志和日志路由。

### 4.2 输出策略

- 控制台保留给 systemd/journald。
- `application.log` 为可由管理器读取的普通应用日志，异步写入。
- `audit.log` 为配置和交易关键操作日志，同步写入。
- 归档命名为 `application.yyyy-MM-dd.i.log.gz` 和 `audit.yyyy-MM-dd.i.log.gz`。

### 4.3 安全策略

- 不为任意 CTP DTO 提供通用反射脱敏后直接输出，避免新字段绕过黑名单。
- 登录、认证、账户、持仓、银行和资金回调只记录事件、请求号、结果和必要业务标识。
- 文件名必须是当前日志目录下的单个文件名；拒绝绝对路径、`..`、目录和符号链接。

## 5. 测试计划

- MDC 作用域嵌套与清理测试。
- 密码、authCode、Token、账户敏感值不进入日志测试。
- HTTP 访问日志包含 requestId/event/status/duration 测试。
- 日志文件列表、tail 上限、路径穿越、符号链接、下载与 SSE 测试。
- Valiant 与 SAR 全量 Maven 测试和 SAR 打包验证。
- SSE 追加、并发冲突、文件轮转、客户端断开和 watchdog 超时测试。
- 并发幂等请求必须等待同步审计写入完成后才能收到成功响应。

## 6. 验收标准

- `rg` 不再匹配登录/认证请求对象的 JSON 日志。
- Valiant 依赖树中 Logback 不再是 compile 依赖。
- SAR 生产根级别为 INFO，日志目录按实例隔离。
- 新增接口通过鉴权和安全测试，旧接口回归测试通过。
- Valiant 和 SAR 全量测试通过。
