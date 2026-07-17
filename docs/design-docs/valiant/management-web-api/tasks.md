# 实施任务清单

> 由 `spec.md` 生成  
> 任务总数: 5  
> 核心原则: 先建后迁后删——先建立外置配置与通用 Web API 契约，再迁移交易接口，接入管理接口，最后改造 App/SAR 生命周期

## 依赖关系总览

```text
Task 1（外置配置存储与契约）
  ├──────────────┐
  ↓              ↓
Task 2          Task 3
（Web 基础设施/交易 API） （管理 API/健康）
  └──────────────┬──────────────┘
                 ↓
Task 4（App 生命周期与 SAR 接入）
  ↓
Task 5（默认 system resource 配置入口）
```

## 变更影响概览

### 文件变更清单

| 文件 | 操作 | 涉及任务 | 说明 |
|------|------|---------|------|
| `src/main/java/com/cyberquant/valiant/management/ConfigStore.java` | 新建 | Task 1 | 外置配置初始化、读取、原子保存、历史和回滚 |
| `src/main/java/com/cyberquant/valiant/management/ConfigSnapshot.java` | 新建 | Task 1 | 当前配置不可变快照 |
| `src/main/java/com/cyberquant/valiant/management/ConfigRevision.java` | 新建 | Task 1 | 历史版本元数据 |
| `src/main/java/com/cyberquant/valiant/management/ConfigSchemaProvider.java` | 新建 | Task 1 | 应用配置 Schema 扩展点 |
| `src/main/java/com/cyberquant/valiant/management/ConfigValidator.java` | 新建 | Task 1 | 应用配置校验扩展点 |
| `src/main/java/com/cyberquant/valiant/management/ConfigValidationResult.java` | 新建 | Task 1 | 校验结果和字段错误 |
| `src/test/java/com/cyberquant/valiant/management/ConfigStoreTest.java` | 新建 | Task 1 | 配置存储与安全测试 |
| `src/main/java/com/cyberquant/valiant/web/WebApi.java` | 新建 | Task 2 | 路由注册抽象 |
| `src/main/java/com/cyberquant/valiant/web/WebApiServer.java` | 新建 | Task 2 | HTTP Server、线程池和生命周期 |
| `src/main/java/com/cyberquant/valiant/web/WebApiServerConfig.java` | 新建 | Task 2 | Server 启动配置 |
| `src/main/java/com/cyberquant/valiant/web/WebApiSupport.java` | 新建 | Task 2 | 鉴权、防重放、请求读取和 JSON 响应 |
| `src/main/java/com/cyberquant/valiant/web/TradingWebApi.java` | 新建 | Task 2 | 迁移现有 `/action` 路由 |
| `src/main/java/com/cyberquant/valiant/web/WebServer.java` | 修改 | Task 2 | 保留兼容包装，避免破坏现有调用方和生命周期测试 |
| `src/test/java/com/cyberquant/valiant/web/TradingWebApiTest.java` | 新建 | Task 2 | 交易行为回归和 Server 隔离测试 |
| `src/test/java/com/cyberquant/valiant/web/WebServerTest.java` | 修改 | Task 2 | 适配兼容包装并保留原有回归覆盖 |
| `src/main/java/com/cyberquant/valiant/management/ApplicationDescriptor.java` | 新建 | Task 3 | 通用应用与协议元数据 |
| `src/main/java/com/cyberquant/valiant/management/RuntimeHealthSnapshot.java` | 新建 | Task 3 | 统一运行健康 DTO |
| `src/main/java/com/cyberquant/valiant/management/RuntimeHealthService.java` | 新建 | Task 3 | 非阻塞健康快照聚合 |
| `src/main/java/com/cyberquant/valiant/management/ManagementWebApi.java` | 新建 | Task 3 | 8 个 `/management/*` 路由 |
| `src/test/java/com/cyberquant/valiant/management/ManagementWebApiTest.java` | 新建 | Task 3 | 管理接口、认证和错误码测试 |
| `src/test/java/com/cyberquant/valiant/management/RuntimeHealthServiceTest.java` | 新建 | Task 3 | 健康状态转换测试 |
| `src/main/java/com/cyberquant/valiant/App.java` | 修改 | Task 4 | 外置配置、两个 Server、状态与进程/会话生命周期编排 |
| `src/test/java/com/cyberquant/valiant/AppManagementLifecycleTest.java` | 新建 | Task 4 | Management 生命周期与错误可用性测试 |
| `../sar/src/main/java/com/cyberquant/sar/Main.java` | 修改 | Task 4 | 将 JAR appConfig URL 交给 Valiant 初始化 |
| `../sar/src/test/java/com/cyberquant/sar/AppConfigBootstrapTest.java` | 新建 | Task 4 | SAR 外置配置初始化与保留测试 |
| `../sar/docs/requirements/in-progress/REQ-001-strategy-manager/PRD.md` | 修改 | Task 4 | 同步无 `v1` 路径和单数 instance 配置约定 |
| `src/main/java/com/cyberquant/valiant/App.java` | 修改 | Task 5 | 增加默认 system resource 配置帮助入口 |
| `../sar/src/main/java/com/cyberquant/sar/Main.java` | 修改 | Task 5 | 使用默认配置帮助入口 |
| `../sar/src/test/java/com/cyberquant/sar/AppConfigBootstrapTest.java` | 修改 | Task 5 | 验证启动读取 Web API 已修改的外置配置 |

### 受影响接口

| 接口 | 变更类型 | 调用方 | 涉及任务 |
|------|---------|--------|---------|
| `App.useConfig(String, URL)` | 新增 | SAR 及后续策略应用入口 | Task 4 |
| `App.useConfig(String)` | 新增 | SAR 及后续使用默认 appConfig.json 的策略应用 | Task 5 |
| `App.useConfig(String, JSONObject)` | 保持兼容 | 现有测试和调用方 | Task 4 |
| `App.start()` | 行为扩展 | 策略应用入口 | Task 4 |
| `App.destroy()` | 保持会话语义 | AutoScheduler | Task 4 |
| `App.stop()` | 行为扩展 | JVM shutdown hook/应用入口 | Task 4 |
| `WebApi.registerRoutes(...)` | 新增 | TradingWebApi、ManagementWebApi | Task 2、3 |
| `ConfigStore.read/save/revisions/rollback()` | 新增 | ManagementWebApi、App | Task 1、3、4 |
| `GET /management/*`、`POST/PUT /management/*` | 新增 | Strategy Manager | Task 3 |
| `POST /action` | 实现迁移、契约不变 | 现有交易 HTTP 客户端 | Task 2、4 |

### 构建系统变更

- 不新增 Maven 依赖；继续使用 JDK `HttpServer`、NIO 和现有 Fastjson2/JUnit 4。
- Valiant 完成后执行本地 `mvn install`，SAR 继续使用当前 `com.cyberquant:valiant:1.2.36` 坐标进行集成编译；不修改 SAR 当前含用户部署配置的 `pom.xml`。

## 风险与假设

| # | 描述 | 影响任务 | 假设/处理 |
|---|------|---------|----------|
| 1 | 每次启动覆盖外置配置会使 API 修改丢失 | Task 1、4 | 已由用户确认：仅外置文件不存在时从 JAR 初始化 |
| 2 | App/WebServer 等核心文件有未提交生命周期加固改动 | Task 2、4 | 在当前工作树上增量 patch；不恢复、不覆盖、不 reset 用户改动 |
| 3 | Management Token 不能依赖 appConfig | Task 3、4 | 从 JVM 属性/环境变量读取；未配置端口时兼容关闭，显式启用时 Token 必须至少 32 字符 |
| 4 | 配置保存后当前 JVM 仍使用旧对象 | Task 3、4 | 明确返回 `restartRequired=true`，health 区分 loaded/stored config version |
| 5 | 外置 JSON 损坏时 App 可能无法构造 | Task 4 | ConfigStore 保留错误，App 以 ERROR 状态启动 ManagementWebApi，允许 PUT/rollback 修复 |
| 6 | `com.sun.net.httpserver.HttpServer` 每实例只有一个 executor | Task 2、3 | Trading 和 Management 使用两个独立 Server 实例及线程池 |
| 7 | 多个 JVM/Store 同时写同一配置可能丢失更新 | Task 1 | 使用 If-Match、JVM 条带锁、OS 文件锁和同文件系统原子替换共同保护 |

## 任务列表

### 任务 1: [x] 实现外置配置存储与扩展契约
- 文件: `management/ConfigStore.java`、`ConfigSnapshot.java`、`ConfigRevision.java`、`ConfigSchemaProvider.java`、`ConfigValidator.java`、`ConfigValidationResult.java`（新建），`ConfigStoreTest.java`（新建）
- 依赖: 无
- spec 映射: 3.1 配置路径/初始化/版本/保存/历史/回滚，3.2 持久性与线程安全，4.2.1、4.2.3、4.2.4、4.2.5，4.3 步骤 1～2
- 说明: 建立不依赖 App/Web 的配置事实源，支持可注入根目录、首次 JAR 模板初始化、安全路径、SHA-256、校验、原子替换、历史和回滚。
- context:
  - `management/ConfigStore.java` — 直接修改目标，新配置所有权边界
  - `tool/MinuteBarStore.java:atomicReplace()/forceDirectory()` — 可参考原子写与 fsync，但不建立代码依赖
  - `App.java:useConfig()/config()` — 后续上游调用方，决定快照接口需求
  - `management/ManagementWebApi.java` — 后续下游消费者，决定版本和错误契约
- 验收标准:
  - [x] `mvn -q -DskipTests compile` 返回 0
  - [x] `mvn -q -Dtest=ConfigStoreTest test` 返回 0
  - [x] 测试确认路径精确为 `.valiant/instance/<appName>/config/appConfig.json`
  - [x] 测试确认首次初始化写入模板、已有文件不覆盖、非法 appName 被拒绝
  - [x] 测试确认 If-Match 冲突不修改文件、成功保存可重读且产生历史
  - [x] 测试确认回滚生成新当前版本且旧历史仍可查询
  - [x] Code Review PASS
- 子任务:
  - [x] 1.1: 定义配置 DTO、校验扩展点和错误类型
  - [x] 1.2: 实现路径权限、模板初始化、读取和 SHA-256
  - [x] 1.3: 实现备份、原子保存、历史和回滚
  - [x] 1.4: 补充 ConfigStore 单元测试

### 任务 2: [x] 抽取 Web API 基础设施并迁移 TradingWebApi
- 文件: `web/WebApi.java`、`WebApiServer.java`、`WebApiServerConfig.java`、`WebApiSupport.java`、`TradingWebApi.java`（新建），`web/WebServer.java`、`WebServerTest.java`（修改），`TradingWebApiTest.java`（新建）
- 依赖: 无
- spec 映射: 3.1 TradingWebApi，3.2 隔离/安全/兼容，4.1，4.2.1、4.2.2、4.2.4，5 单 Server 备选方案
- 说明: 抽取可复用的 Server 生命周期和请求保护，将现有 `/action` handler 迁入 TradingWebApi；保留 WebServer 兼容包装，避免破坏现有调用方。
- context:
  - `web/WebServer.java:init/actionHandler/destroy()` — 直接迁移来源，包含当前未提交安全和排空逻辑
  - `Action.java` — `/action` 下游，方法白名单和业务语义不得变化
  - `App.java:initWebServer()/destroy()` — 上游生命周期调用方，Task 4 再迁移
  - `web/WebServerTest.java` — 现有 executor、反射路由和请求限制回归测试
- 验收标准:
  - [x] `mvn -q -DskipTests compile` 返回 0
  - [x] `mvn -q -Dtest=WebServerTest,TradingWebApiTest test` 返回 0
  - [x] `/action` 的 10 个白名单方法、请求格式、认证、时间戳和幂等语义保持不变
  - [x] WebApiServer 重复启停幂等且 destroy 后 executor 终止
  - [x] WebServer 兼容类仍可被现有代码构造和启停
  - [x] Code Review PASS
- 子任务:
  - [x] 2.1: 定义 WebApi、ServerConfig 和通用支持类
  - [x] 2.2: 实现独立有界线程池的 WebApiServer
  - [x] 2.3: 将 `/action` 路由迁入 TradingWebApi 并保留 WebServer 包装
  - [x] 2.4: 补充交易接口与生命周期回归测试

### 任务 3: [x] 实现 ManagementWebApi 与运行健康
- 文件: `management/ApplicationDescriptor.java`、`RuntimeHealthSnapshot.java`、`RuntimeHealthService.java`、`ManagementWebApi.java`、相关请求/响应 DTO（新建），`ManagementWebApiTest.java`、`RuntimeHealthServiceTest.java`（新建）
- 依赖: Task 1、Task 2
- spec 映射: 3.1 八个管理接口/认证/健康，3.2 错误码与隔离，4.2.1、4.2.2、4.2.4、4.2.5，4.3 步骤 3～5，8 可观测与配置参数
- 说明: 基于 ConfigStore 和独立 WebApiServer 实现全部管理路由、统一错误响应、认证、配置幂等写和非阻塞健康快照。
- context:
  - `management/ConfigStore.java` — 配置读写下游
  - `web/WebApiServer.java`、`WebApiSupport.java` — HTTP 上游基础设施
  - `App.java:init/destroy/stop()` — Task 4 将驱动健康状态和 Server 生命周期
  - `adapter/MdApi.java:healthSnapshot()` — 行情健康原始数据
  - `tool/Dispatcher.java:healthSnapshot()` — 管线和存储健康原始数据
- 验收标准:
  - [x] `mvn -q -DskipTests compile` 返回 0
  - [x] `mvn -q -Dtest=ManagementWebApiTest,RuntimeHealthServiceTest test` 返回 0
  - [x] 8 个 `/management/*` 路由的方法、状态码和 JSON 字段与 spec 一致
  - [x] 未授权请求返回 401；版本冲突返回 409；配置正文不进入测试日志捕获
  - [x] PUT/rollback 返回 `restartRequired=true` 和新 ETag/version
  - [x] 阻塞 Trading Server executor 时 Management health 仍可在独立 Server 返回
  - [x] Code Review PASS
- 子任务:
  - [x] 3.1: 定义应用元数据、统一健康和 API 错误 DTO
  - [x] 3.2: 实现 Metadata/Health/Schema/Config GET 路由
  - [x] 3.3: 实现 Validate/PUT/Revisions/Rollback 路由
  - [x] 3.4: 补充认证、错误码、幂等和隔离测试

### 任务 4: [x] 接入 App 生命周期与 SAR 冷启动
- 文件: `valiant/App.java`（修改）、`AppManagementLifecycleTest.java`（新建）、`sar/Main.java`（修改）、`sar/AppConfigBootstrapTest.java`（新建）、SAR PRD（修改）
- 依赖: Task 1、Task 2、Task 3
- spec 映射: 1 全部、2 全部、3.1 启动/生命周期/多应用、3.2 兼容与测试，4.1、4.2.1、4.3 全部、4.4、5、7、8
- 说明: 在当前 App 生命周期加固代码上接入 ConfigStore、ManagementWebApi、TradingWebApi 和健康状态；迁移 SAR Main 使用 JAR URL，验证首次初始化与重启保留外置配置，并同步 PRD 最终约定。
- context:
  - `App.java:useConfig/start/init/destroy/stop()` — 直接修改核心，必须保留当前调度与异步销毁协调
  - `AutoScheduler.java:schedule()` — `App.start()` 下游，可能同步进入 init
  - `MdApi.java:healthSnapshot()/shutdownCompletion()` — 健康与销毁依赖
  - `WebServer.java` / `TradingWebApi.java` — 交易会话 HTTP 生命周期
  - `ManagementWebApi.java` — 进程级 HTTP 生命周期
  - `sar/Main.java:main()` — 上游策略应用入口
  - `sar/src/main/resources/appConfig.json` — JAR 启动模板，只读、不修改
- 验收标准:
  - [x] Valiant `mvn -q test` 返回 0
  - [x] Valiant `mvn -q -DskipTests install` 返回 0 后，SAR 在本机 JDK 25 使用 `mvn -q -Dmaven.compiler.proc=full -Dmaven.compiler.release=22 test` 返回 0
  - [x] App.start 先启动 ManagementWebApi 再调度；App.destroy 后管理接口仍可访问；App.stop 后关闭
  - [x] CTP/Strategy 初始化失败时 health 可访问并返回 ERROR 和原因
  - [x] SAR 首次运行创建精确外置路径，第二次运行不覆盖已修改外置配置
  - [x] 当前 WebServer `/action` 回归测试、行情生命周期测试和 SAR 原有测试全部通过
  - [x] PRD 不再包含 `/management/v1` 或 `.valiant/instances/` 旧约定
  - [x] Code Review PASS
- 子任务:
  - [x] 4.1: 为 App 增加资源配置入口、ConfigStore 和运行状态
  - [x] 4.2: 编排 Management/Trading 两级生命周期并保留现有销毁协调
  - [x] 4.3: 迁移 SAR Main 并补充冷启动测试
  - [x] 4.4: 执行两个仓库全量测试并同步 PRD

### 任务 5: [x] 增加默认 system resource 配置帮助入口
- 文件: `valiant/App.java`、`sar/Main.java`、`sar/AppConfigBootstrapTest.java`、`spec.md`、`tasks.md`
- 依赖: Task 4
- spec 映射: 3.1 配置入口，4.3 启动配置流程
- 说明: App 默认从 system resource 获取 `appConfig.json`，由 ConfigStore 初始化并读取同一个外置事实源；SAR 不再自行解析资源 URL。
- 验收标准:
  - [x] Valiant 全量测试通过并完成本地 install
  - [x] SAR 全量测试通过
  - [x] 测试确认首次启动写入精确外置路径
  - [x] 测试确认 Web API 修改外置配置后，下次策略启动读取修改结果而非 JAR 模板
  - [x] Code Review PASS
- 子任务:
  - [x] 5.1: App 增加 `useConfig(String appName)` 帮助入口
  - [x] 5.2: SAR Main 使用默认帮助入口
  - [x] 5.3: 更新配置启动回归测试和设计文档

## Spec 覆盖映射

| Spec 章节 | 任务 | 说明 |
|-----------|------|------|
| 1 背景 | Task 4 | 最终接入解决现有 classpath 配置和故障不可观测问题 |
| 2 目标/非目标 | Task 1～4 | 配置、HTTP 隔离、生命周期和边界共同覆盖 |
| 3.1 功能性需求 | Task 1～4 | 按配置、Web 基础、管理路由、集成拆分 |
| 3.2 非功能性需求 | Task 1～4 | 原子性、线程隔离、兼容、安全和测试 |
| 4.1 方案概览 | Task 2～4 | 两个 API Server 与统一 App 编排 |
| 4.2 组件设计 | Task 1～3 | 各核心组件和接口逐层建立 |
| 4.3 核心逻辑 | Task 1、3、4 | 初始化、读写、状态和重启语义 |
| 4.4 优劣分析 | Task 4 | 通过集成验收验证取舍 |
| 5 备选方案 | Task 2、4 | 保持双 Server、不覆盖外置配置 |
| 6 业界调研 | N/A | 无外部实现任务，仅采用标准 HTTP/NIO 语义 |
| 7 测试计划 | Task 1～4 | 每个任务单测，Task 4 全量集成 |
| 8 可观测与运维 | Task 3、4 | 日志、健康、JVM/环境配置和 PRD |
