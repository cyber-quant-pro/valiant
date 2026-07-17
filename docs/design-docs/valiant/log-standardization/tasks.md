# 实施任务清单

> 由 `spec.md` 生成
> 任务总数: 5
> 核心原则: 先建立跨切面日志契约，再迁移调用方和输出配置，最后集成日志查看与验证

## 依赖关系总览

```text
Task 1（日志契约与安全基础）
  ├──────────────┐
  ↓              ↓
Task 2          Task 3
（HTTP/管理日志接口） （CTP/生命周期迁移）
  └──────────────┬──────────────┘
                 ↓
Task 4（SAR 配置与集成验证）
```

## 变更影响概览

### 文件变更清单

| 文件 | 操作 | 涉及任务 | 说明 |
|------|------|---------|------|
| `logging/LoggingContext.java`、`LogEvents.java`、`AuditLog.java` | 新建 | Task 1 | MDC、事件与审计契约 |
| `WebApiSupport.java`、`WebApi.java`、`WebApiServer.java` | 修改 | Task 1～2 | 请求日志、上下文传播和长连接清理 |
| `management/LogFileService.java` | 新建 | Task 2 | 原子、安全的日志文件访问 |
| `ManagementWebApi.java`、`TradingWebApi.java` | 修改 | Task 2 | 请求上下文、访问日志和日志接口 |
| `App.java`、`MdApi.java`、`TdApi.java`、`RequestUtils.java` | 修改 | Task 3 | 生命周期、CTP 安全日志 |
| `Dispatcher.java`、`RenkoDispatcher.java`、`AutoScheduler.java` | 修改 | Task 3 | 异步 MDC 传播 |
| `Action.java`、`Contract.java`、`Order.java`、`Trade.java` | 修改 | Task 3 | 移除完整业务对象日志 |
| `LogContext.java`、`LogUtils.java` | 修改 | Task 3 | 兼容废弃且禁止字段值输出 |
| Valiant/SAR `pom.xml` 与 Logback 配置 | 修改 | Task 4 | 依赖边界和标准输出 |
| `*Logging*Test.java`、`LogFileServiceTest.java`、`ManagementWebApiTest.java` | 新建/修改 | Task 1～4 | 单元与集成回归测试 |
| SAR `SarStrategy.java`、`LoggingConfigurationTest.java`、PRD | 修改/新建 | Task 4 | 策略日志脱敏与接口文档 |
| `LogEvents.java` 与事件调用方 | 修改 | Task 5 | 消除事件名硬编码并统一事件契约 |

### 受影响接口

| 接口 | 变更类型 | 调用方 | 涉及任务 |
|------|---------|--------|---------|
| `GET /management/logs/files` | 新增 | Strategy Manager | Task 2 |
| `GET /management/logs/tail` | 新增 | Strategy Manager | Task 2 |
| `GET /management/logs/download` | 新增 | Strategy Manager | Task 2 |
| `GET /management/logs/stream` | 新增 | Strategy Manager | Task 2 |
| 现有 Management 与 `/action` | 行为增强 | 现有客户端 | Task 2 |

### 构建系统变更

- Valiant 将 `logback-classic` 替换为 `slf4j-api`。
- SAR 显式增加 `logback-classic` 运行实现。

## 风险与假设

| # | 描述 | 影响任务 | 假设/处理 |
|---|------|---------|-----------|
| 1 | SSE 会占用管理线程 | Task 2 | 提高管理线程数，限制单流持续时间并响应断连 |
| 2 | 日志初始化早于 App 创建 | Task 4 | appName 通过 Logback 属性/JVM 属性提供，SAR 默认值为 sar |
| 3 | CTP DTO 字段随供应商升级变化 | Task 3 | 禁止原始 DTO 日志，只记录白名单摘要 |

## 任务列表

### 任务 1: [x] 建立日志契约与安全基础
- 依赖: 无
- spec 映射: 3.1.1～3.1.2、4.1、4.3
- 验收标准:
  - [x] Valiant 编译通过
  - [x] MDC 嵌套作用域测试通过且线程上下文无泄漏
  - [x] 审计 Logger 使用独立固定名称
  - [x] Code Review PASS
- 子任务:
  - [x] 1.1 新增 LoggingContext、LogEvents、AuditLog
  - [x] 1.2 清理未使用的旧 LogUtils/LogContext（为兼容保留并标记废弃，禁止输出字段值）
  - [x] 1.3 补充基础单元测试

### 任务 2: [x] 接入 HTTP 链路与管理日志接口
- 依赖: Task 1
- spec 映射: 3.1.3、3.1.5～3.1.6、4.1
- 验收标准:
  - [x] 新增四个日志接口均需认证
  - [x] 路径穿越和符号链接请求被拒绝
  - [x] tail 行数与扫描字节有界
  - [x] 请求日志包含 event/requestId/status/duration
  - [x] 原有 Web API 测试通过
  - [x] Code Review PASS
- 子任务:
  - [x] 2.1 实现 LogFileService
  - [x] 2.2 扩展 ManagementWebApi 路由
  - [x] 2.3 接入 Management/Trading 请求上下文与访问日志
  - [x] 2.4 补充接口与安全测试

### 任务 3: [x] 迁移 CTP 与应用生命周期日志
- 依赖: Task 1
- spec 映射: 3.1.4、4.3
- 验收标准:
  - [x] 登录密码、authCode、账户资金值不进入日志
  - [x] CTP DEBUG 日志不再 eager 序列化原始 DTO
  - [x] 生命周期和关键交易操作使用稳定 event
  - [x] 异常日志保留安全现场与堆栈
  - [x] Code Review PASS
- 子任务:
  - [x] 3.1 删除/改造 CTP 原始 JSON 日志
  - [x] 3.2 接入 App 基础上下文和生命周期审计
  - [x] 3.3 修正无堆栈和重复错误日志
  - [x] 3.4 补充敏感日志回归测试

### 任务 4: [x] 统一 SAR 日志配置并完成集成验证
- 依赖: Task 2、Task 3
- spec 映射: 3.1.7、4.2、5、6
- 验收标准:
  - [x] Valiant 只编译依赖 SLF4J API
  - [x] SAR 日志写入实例目录，生产根级别 INFO
  - [x] 普通日志异步非阻塞，审计日志独立同步写入
  - [x] Valiant/SAR 全量测试和 SAR package 通过
  - [x] Code Review PASS
- 子任务:
  - [x] 4.1 调整 Maven 依赖
  - [x] 4.2 更新生产与测试 Logback 配置
  - [x] 4.3 移除 SAR 完整账户日志
  - [x] 4.4 执行格式、静态和全量测试检查

### 任务 5: [x] 统一剩余日志事件常量
- 依赖: Task 1～4
- spec 映射: 3.1.2、4.1、5
- 验收标准:
  - [x] Valiant 与 SAR 生产代码不存在 `event=xxx` 字面量
  - [x] 所有稳定事件名称由 `LogEvents` 统一定义
  - [x] 事件常量回归测试与两仓库测试通过
  - [x] Code Review PASS
- 子任务:
  - [x] 5.1 将 8 个遗漏事件补充到 LogEvents
  - [x] 5.2 替换 Valiant、SAR 与现有测试中的事件名硬编码
  - [x] 5.3 增加硬编码事件回归扫描并执行验证

## Spec 覆盖映射

| Spec 章节 | 任务 |
|-----------|------|
| 1～2 背景与目标 | Task 1～5 |
| 3.1.1～3.1.2 日志契约 | Task 1、Task 5 |
| 3.1.3、3.1.5～3.1.6 HTTP/日志接口 | Task 2 |
| 3.1.4 CTP 安全日志 | Task 3 |
| 3.1.7 输出配置 | Task 4 |
| 3.2 非功能需求 | Task 1～4 |
| 4 设计方案 | Task 1～4 |
| 5～6 测试与验收 | Task 4 |
