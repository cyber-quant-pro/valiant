# Feature: Valiant 配置与健康管理 Web API

**作者**: Codex  
**日期**: 2026-07-17  
**状态**: Approved（基于 2026-07-16～17 对话确认）

---

## 1. 背景 (Background)

### 1.1 问题描述

- Valiant 当前只提供交易 `/action` HTTP 接口，没有统一的应用元数据、配置管理和应用健康接口。
- 策略应用从 fat JAR classpath 读取 `appConfig.json`，JAR 内资源不可写，无法让 Strategy Manager 编辑并持久化配置。
- 当前交易 WebServer 在 CTP 和 Strategy 初始化后启动，并随交易会话销毁；当配置、CTP 或 Strategy 初始化失败时，外部无法通过 HTTP 查询原因或修复配置。
- SAR 只是首个策略应用，Valiant 管理能力必须面向后续其他策略应用，不得写死 SAR 类或配置字段。

### 1.2 现状分析

- SAR 启动链路：`Main` 从 classpath 解析 `appConfig.json` → `App.useConfig("sar", JSONObject)` → 注册 `SarStrategy` → `App.start()`。
- Valiant 进程链路：`App.start()` 启动 `AutoScheduler`；交易时段由 `App.init()` 初始化 CTP、Strategy、Tool、行情 Dispatcher 和现有 `WebServer`。
- 现有 `WebServer` 仅注册 `POST /action`，已具备 loopback 绑定、Bearer Token、时间戳防重放、写操作幂等键、方法白名单、64 KiB 请求限制、独立线程池和 handler 排空能力。
- `App.config` 是构造时传入的 `final JSONObject`；配置保存后不支持可靠热更新，必须重启应用后重新加载。
- `MdApi.healthSnapshot()` 已提供连接、订阅、最后 Tick、重连和 Dispatcher 健康数据，可供统一健康接口聚合。
- `App.java`、`WebServer.java`、`MdApi.java` 等文件已有未提交生命周期加固改动，本功能必须在其基础上增量实现，不得覆盖或回退。

### 1.3 主要使用场景

- 新策略 JAR 首次启动时，将 JAR 内 `appConfig.json` 初始化到外置配置文件。
- Strategy Manager 通过 SSH 通道访问 Management Web API，读取、校验、修改、查询历史和回滚配置。
- Strategy Manager 发布或重启应用后，通过健康接口等待策略状态进入 `READY`。
- 配置、CTP 或 Strategy 初始化失败时，Management Web API 仍可访问并返回错误原因。
- SAR 之外的新策略应用使用相同管理协议接入，无需修改 Strategy Manager 核心逻辑。

## 2. 目标 (Goals)

- 将外置文件 `~/.valiant/instance/${appName}/config/appConfig.json` 作为启动后的配置事实源。
- 外置文件不存在时使用 JAR 内 `appConfig.json` 初始化；文件已存在时启动不得覆盖，保证 API 修改可跨重启生效。
- 提供独立的 `TradingWebApi` 和 `ManagementWebApi`，复用通用 HTTP Server 基础设施，但使用独立端口、线程池、认证和生命周期。
- 提供元数据、健康、配置 Schema、配置读取、校验、保存、历史和回滚接口。
- 配置写入具备校验、版本冲突检测、备份、fsync 和同目录原子替换能力。
- Management Web API 在交易会话外和交易初始化失败时保持可用。

### 2.1 非目标 (Non-Goals)

- 不通过 Valiant HTTP 接口上传 JAR、创建 systemd unit、启停或重启进程；这些继续由 Strategy Manager 经 SSH/systemd 完成。
- MVP 不支持配置热更新；保存成功返回 `restartRequired=true`。
- 不引入数据库、中心控制服务或服务器常驻 Agent。
- 不把 SAR 的 `riskConfig.json`、`filterConfig.json` 合并到通用 `appConfig.json`。
- 不向公网暴露管理接口；仅监听 loopback。
- 不在本功能中改变现有交易动作的业务语义和白名单。

## 3. 需求细化 (Requirements)

### 3.1 功能性需求

- Valiant 必须验证 `appName` 仅包含 `[A-Za-z0-9._-]+`，防止目录穿越。
- 默认配置路径必须是 `${user.home}/.valiant/instance/${appName}/config/appConfig.json`；测试允许注入临时根目录。
- `App.useConfig(String appName)` 默认从 system resource 获取 `appConfig.json`；仅当外置文件不存在时复制并原子落盘，随后始终从外置文件解析运行配置。
- 保留接收 JAR 配置资源的重载，供自定义资源名和测试使用。
- 必须保留 `App.useConfig(String, JSONObject)` 兼容现有测试和调用方；SAR 迁移到新的资源入口。
- 配置版本使用完整内容的 SHA-256，作为客户端不可解释的 opaque version 和 HTTP ETag。
- 保存配置必须检查 `If-Match`，校验失败或版本冲突不得修改当前文件。
- 保存前必须保存当前版本历史；写入使用同目录临时文件、文件 `force(true)` 和 `ATOMIC_MOVE + REPLACE_EXISTING`。
- 必须支持配置历史列表和按目标版本回滚；回滚生成新当前版本，不删除历史。
- 配置目录和文件在 POSIX 文件系统上分别设置为仅当前用户可访问的 `0700`、`0600`。
- 新增 `TradingWebApi` 承载现有 `/action` 行为；新增 `ManagementWebApi` 承载下列接口：
  - `GET /management/metadata`
  - `GET /management/health`
  - `GET /management/config/schema`
  - `GET /management/config`
  - `POST /management/config/validate`
  - `PUT /management/config`
  - `GET /management/config/revisions`
  - `POST /management/config/rollback`
- Management Web API 必须使用独立固定端口和独立 Bearer Token；端口和 Token 来自 JVM 参数或环境变量，不依赖可损坏的 `appConfig.json`。
- Management Web API 未配置时保持向后兼容并明确记录禁用原因；配置了端口但 Token 缺失或过短时必须 fail-fast。
- 配置写接口必须复用时间戳和幂等键保护；读取接口至少要求 Bearer Token。
- 配置正文、账户、密码、Token 和包含敏感字段的响应不得写入日志。
- 健康接口必须返回 `applicationId`、`instanceId`、`applicationVersion`、`configVersion`、`strategyStatus`、`lifecycleStatus`、`marketDataStatus`、`updatedAt` 和 `reason`。
- Management Web API 必须在 `App.start()` 中先于 `AutoScheduler.schedule()` 启动；`App.destroy()` 不得停止它，只有进程级 `App.stop()` 才停止。
- `App.init()` 失败后必须保留决定性错误状态；健康查询不得等待 CTP 初始化锁。

### 3.2 非功能性需求

- 保持 Java 22、现有 `Strategy` 回调和公开交易 `Action` API 兼容。
- 两个 Web API 使用独立有界线程池；交易请求阻塞不得影响管理健康查询。
- 所有 HTTP 服务启停和配置写操作必须幂等、线程安全。
- 默认仅绑定 `InetAddress.getLoopbackAddress()`，不启用 TLS；远程访问由 SSH 隧道保护。
- HTTP 错误使用统一 JSON：`code`、`message`、`requestId`，不得泄露敏感正文或堆栈。
- 版本冲突返回 409，认证失败返回 401，校验失败返回 400，请求过大返回 413，内部持久化失败返回 500。
- Java 22 下 `mvn test` 必须通过；新增测试不得写真实用户目录或依赖固定端口。
- 必须覆盖配置初始化、路径安全、原子保存、版本冲突、历史回滚、API 鉴权、生命周期隔离和 SAR 接入测试。

## 4. 设计方案 (Design)

### 4.1 方案概览

Valiant 在同一 JVM 内运行两个独立 Web API Server：进程级 `ManagementWebApi` 始终提供配置与健康能力；会话级 `TradingWebApi` 仅在交易依赖可用时提供 `/action`。两者复用通用 HTTP 基础组件，但不共享端口、线程池、Token 或日志策略。

外置 `ConfigStore` 拥有配置文件及历史版本。策略应用只提供应用元数据、可选 Schema 和扩展校验器；Valiant 核心不理解应用私有字段。

### 4.2 组件设计 (Component Design)

#### 4.2.1 核心类/模块设计

- `management.ConfigStore`：路径、初始化、读取、SHA-256、校验、原子写入、历史和回滚。
- `management.ConfigSnapshot` / `ConfigRevision`：不可变配置快照与历史元数据。
- `management.ConfigSchemaProvider` / `ConfigValidator`：应用扩展点，默认实现接受任意 JSON object。
- `management.RuntimeHealthService`：维护不可变/volatile 运行状态快照并聚合 `MdApi` 健康数据。
- `web.WebApi`：路由注册抽象。
- `web.WebApiServer`：监听、独立 executor、启停和公共请求约束。
- `web.TradingWebApi`：迁移现有 `/action` handler，不改变白名单和动作语义。
- `management.ManagementWebApi`：管理路由、DTO、错误映射和敏感日志策略。
- `App`：拥有 ConfigStore、两个 Server 和运行状态；区分交易会话 `destroy()` 与进程 `stop()`。

#### 4.2.2 接口设计

- HTTP 路径不包含版本段；`GET /management/metadata` 返回 `protocolVersion=1` 和能力列表。
- `GET /management/config` 返回配置、SHA-256 version、Schema version、更新时间和 ETag。
- `PUT /management/config` 使用 `If-Match` 和 `X-Idempotency-Key`，成功返回新版本及 `restartRequired=true`。
- `POST /management/config/rollback` 使用相同并发与幂等保护。
- Java 扩展点保持最小：`ConfigSchemaProvider.schema()`、`ConfigValidator.validate(JSONObject)`；后续需要时再扩展 StrategyFactory/HealthContributor。

#### 4.2.3 数据模型

- 当前配置：`~/.valiant/instance/${appName}/config/appConfig.json`。
- 历史目录：同级 `revisions/`，以配置 SHA-256 标识不可变历史文件。
- 版本：规范化写入字节的 SHA-256；客户端不得假设版本递增。
- 配置 Schema：JSON object；默认 `{ "type": "object" }`。

#### 4.2.4 并发模型

- `ConfigStore` 用实例读写锁、JVM 条带锁和 OS 文件锁保护读取、保存和回滚；磁盘 fsync 与原子替换是进程崩溃一致性边界。
- 每个 `WebApiServer` 拥有独立有界 executor。
- Runtime health 以不可变快照通过 volatile 引用发布，HTTP 查询不获取 `App.init/destroy` 的长时间锁。
- 交易会话销毁先停止并排空 TradingWebApi，再释放 MD/Strategy/TD；ManagementWebApi 不参与会话销毁。

#### 4.2.5 错误处理

- 配置缺失且 JAR 模板不可读：记录 `CONFIG_TEMPLATE_UNAVAILABLE`，应用启动失败。
- 外置 JSON 损坏：ManagementWebApi 保持可启动，health 返回 ERROR；配置 GET 返回明确错误，PUT/rollback 可用于修复。
- 原子移动前写入或 force 失败：保留旧当前配置并返回 `CONFIG_PERSIST_FAILED`；rename 后目录 fsync 失败返回 `CONFIG_COMMIT_UNCERTAIN`，客户端必须重新读取版本确认结果。
- 网络超时后客户端可使用相同幂等键重试；版本检查防止重复覆盖。
- Management Server 启动失败：当显式配置启用时 `App.start()` fail-fast，避免实例处于不可管理的假正常状态。

### 4.3 核心逻辑实现

1. SAR 调用 `App.useConfig(appName)`，由 App 从 system resource 获取 classpath `appConfig.json`。
2. App 创建 ConfigStore；文件不存在时以 JAR 字节初始化，存在时不覆盖；读取外置快照作为本次 JVM 配置。
3. `App.start()` 先启动 ManagementWebApi 并发布 STARTING 状态，再启动调度器。
4. 交易时段 `App.init()` 更新 INITIALIZING → ACTIVE/ERROR，初始化 TradingWebApi；非交易时段保持 DORMANT。
5. PUT/rollback 只修改磁盘事实源并返回 restartRequired；当前 JVM 继续使用启动时配置，health 分别暴露 loadedConfigVersion 与 storedConfigVersion。
6. `App.stop()` 关闭调度器和交易会话，最后关闭 ManagementWebApi。

### 4.4 方案优劣分析

- 优点：配置可持久化、管理面在交易故障时仍可用、HTTP 代码复用且风险隔离、支持多应用。
- 局限：两个 loopback 端口和线程池略增资源；配置修改必须重启；单进程外的并发写不受 Java 锁保护，依赖版本和原子替换防冲突。

## 5. 备选方案 (Alternatives Considered)

- 单个 Server/线程池同时承载 `/action` 和 `/management`：交易 I/O 可能耗尽工作线程并阻断健康与修复，放弃。
- 每次启动都用 JAR 模板覆盖外置配置：会使 API 修改在重启时丢失，与重启生效目标冲突，放弃。
- 直接修改 JAR：fat JAR 资源不可安全原地写入，放弃。
- 由 Strategy Manager 通过 SCP 直接覆盖配置：绕过应用校验、版本控制和原子写入，放弃。

## 6. 业界调研 (Industry Research)

本功能不依赖外部协议或第三方框架；采用 HTTP ETag/If-Match、内容哈希版本、临时文件 + fsync + 原子 rename 等通用做法。实现阶段不新增互联网依赖。

## 7. 测试计划 (Test Plan)

### 7.1 单元测试

- ConfigStore 路径、首次初始化、保留现有文件、无效 appName、SHA-256、版本冲突、保存、历史和回滚。
- WebApi 认证、方法限制、请求大小、幂等键、JSON 错误和敏感日志约束。
- RuntimeHealthService 状态转换和 MdApi 状态映射。

### 7.2 集成测试

- Management 和 Trading 使用独立随机端口/线程池；阻塞交易请求不影响 health。
- App.start/destroy/stop 生命周期验证。
- SAR 从 classpath 模板初始化临时 user.home，并从外置配置读取。

### 7.3 性能测试（如适用）

- MVP 不做独立压测；有界线程池、64 KiB 配置请求上限和低频管理调用足以覆盖预期单人场景。

## 8. 可观测性 & 运维 (Observability & Operations)

### 8.1 可观测性

- 记录 Server 启停、绑定端口、配置版本变化、回滚结果和状态转换；不记录配置正文和 Token。
- health 返回决定性错误码和原因，Strategy Manager 负责轮询与展示。

### 8.2 配置参数 (Configuration)

| 参数名 | 类型 | 默认值 | 说明 | 是否支持动态修改 |
|--------|------|--------|------|------------------|
| `valiant.management.port` / `VALIANT_MANAGEMENT_PORT` | int | 未配置（关闭） | 管理服务固定 loopback 端口 | 否 |
| `valiant.management.token` / `VALIANT_MANAGEMENT_TOKEN` | string | 无 | 管理 Bearer Token，至少 32 字符 | 否 |

### 8.3 运维接口 (Operations Interfaces)

- 8 个 `/management/*` HTTP 接口；JAR/service 管理继续通过 SSH/systemd。

### 8.4 运维注意事项 (Operations Considerations)

- 首次启用需在 systemd unit 中提供管理端口和 Token；未配置保持兼容关闭。
- 回滚 Valiant 版本不会删除外置配置和 revisions；旧版本仍可读取普通 JSON 当前文件。

## 9. Changelog

| 日期 | 变更内容 | 作者 |
|------|----------|------|
| 2026-07-17 | 增加默认 system resource 配置帮助入口，统一策略启动与 Web API 配置事实源 | Codex |
| 2026-07-17 | Tasks 1～4 实现、测试和双 reviewer 复审完成 | Codex |
| 2026-07-17 | 基于已确认 PRD、接口、命名和配置初始化语义创建 | Codex |

## 10. 参考资料 (References)

- SAR `docs/requirements/in-progress/REQ-001-strategy-manager/PRD.md`
- Valiant `docs/design-docs/valiant/lifecycle-hardening/spec.md`
