# 实施任务清单

> 由 `spec.md` 生成  
> 任务总数: 8
> 核心原则: 分别修复生命周期、请求关联和行情时序，再用集成测试统一验证线程与数据契约

## 依赖关系总览

Task 1（加固生命周期与失败路径）
Task 2（修复 CTP Future 生命周期）
Task 3（修复 bar 聚合与回调时序）
  └──────────────┬──────────────┘
                 ↓
Task 4（补充自动化测试） ← 依赖 Task 1、2、3
                 ↓
Task 5（实盘行情与 Bar 管线加固） ← 依赖 Task 1、2、3、4
                 ↓
Task 6（修复实盘 Bar 交付与聚合关键风险） ← 依赖 Task 5
                 ↓
Task 7（移除 CTP 回调中的同步 webhook） ← 依赖 Task 2
Task 8（隔离单合约行情异常） ← 依赖 Task 5、6

## 变更影响概览

### 文件变更清单

| 文件 | 操作 | 涉及任务 | 说明 |
|------|------|---------|------|
| `src/main/java/com/cyberquant/valiant/App.java` | 修改 | Task 1 | 持有调度器、提供进程级停止、隔离组件清理 |
| `src/main/java/com/cyberquant/valiant/tool/AutoScheduler.java` | 修改 | Task 1 | 幂等调度、异常保护、显式关闭线程池 |
| `src/main/java/com/cyberquant/valiant/tool/RenkoDispatcher.java` | 修改 | Task 1 | 补齐禁用中组件的 executor 关闭与等待 |
| `src/main/java/com/cyberquant/valiant/web/WebServer.java` | 修改 | Task 1 | 持有并关闭 HTTP executor |
| `src/main/java/com/cyberquant/valiant/utils/PostUtils.java` | 修改 | Task 1 | webhook 缺失时安全返回并扩大异常保护范围 |
| `src/main/java/com/cyberquant/valiant/utils/RequestUtils.java` | 修改 | Task 2 | 线程安全请求注册、响应聚合与全路径清理 |
| `src/main/java/com/cyberquant/valiant/adapter/TdApi.java` | 修改 | Task 2 | 关联报单回调并完成 Future |
| `src/main/java/com/cyberquant/valiant/adapter/MdApi.java` | 修改 | Task 2 | 通用错误回调完成对应 Future |
| `src/main/java/com/cyberquant/valiant/tool/Dispatcher.java` | 修改 | Task 3、5、6、8 | 同合约 tick 串行、写盘屏障、bar 时间、Strategy 回调顺序和合约级故障隔离 |
| `src/main/java/com/cyberquant/valiant/utils/FileUtils.java` | 修改 | Task 3 | 提供可传播写入失败的严格追加接口 |
| `src/test/java/com/cyberquant/valiant/tool/AutoSchedulerTest.java` | 新建 | Task 4 | 验证调度幂等、任务异常隔离和关闭行为 |
| `src/test/java/com/cyberquant/valiant/web/WebServerTest.java` | 新建 | Task 4 | 验证 executor 随 Server 销毁 |
| `src/test/java/com/cyberquant/valiant/utils/PostUtilsTest.java` | 新建 | Task 4 | 验证未配置 webhook 不发请求且不抛异常 |
| `src/test/java/com/cyberquant/valiant/utils/RequestUtilsTest.java` | 新建 | Task 4 | 验证请求成功、错误、超时和并发清理 |
| `src/test/java/com/cyberquant/valiant/tool/DispatcherTest.java` | 新建 | Task 4 | 验证 tick、bar 时间和 Strategy 回调顺序 |
| `src/main/java/com/cyberquant/valiant/type/Tick.java` | 修改 | Task 5 | 严格解析、事件时间与快照隔离 |
| `src/main/java/com/cyberquant/valiant/type/Bar.java` | 修改 | Task 5 | Bar 快照与确定性标识支持 |
| `src/main/java/com/cyberquant/valiant/tool/MinuteBarStore.java` | 新建 | Task 5 | 原子幂等分钟 Bar 日志和严格恢复 |
| `src/main/java/com/cyberquant/valiant/adapter/MdApi.java` | 修改 | Task 5 | 行情重连、登录订阅恢复和新鲜度状态机 |
| `src/main/java/com/cyberquant/valiant/Action.java` | 修改 | Task 5 | 行情降级时拒绝开仓，保留平仓撤单 |
| `src/main/java/com/cyberquant/valiant/utils/FileUtils.java` | 修改 | Task 5 | 严格 CSV 校验与资源关闭 |
| `src/test/java/com/cyberquant/valiant/tool/DispatcherLivePipelineTest.java` | 新建/修改 | Task 5、6、8 | 事件时间、顺序、合约级隔离、跨日存储与恢复测试 |
| `src/test/java/com/cyberquant/valiant/tool/MinuteBarStoreTest.java` | 新建 | Task 5 | WAL、CRC、幂等、checkpoint 与交易日发现测试 |
| `src/test/java/com/cyberquant/valiant/type/TickTest.java` | 新建 | Task 5 | 严格解析和日期边界测试 |
| `src/main/java/com/cyberquant/valiant/utils/RequestUtils.java` | 修改 | Task 5 | 断线时异常完成 MD 固定请求 ID |
| `src/test/java/com/cyberquant/valiant/tool/DispatcherTest.java` | 修改 | Task 5 | 适配事件时间窗口内部状态并保留原回归测试 |
| `pom.xml` | 修改 | Task 5 | 固定 Java 22 release、编译器和 JDK 25 可用的 Lombok processor |
| `src/main/java/com/cyberquant/valiant/tool/BarSessionCalendar.java` | 新建 | Task 6 | 合约级收盘时间和聚合截止点 |
| `src/main/java/com/cyberquant/valiant/type/Contract.java` | 修改 | Task 6 | 提供国债最后交易日收盘判断所需到期日 |
| `src/main/java/com/cyberquant/valiant/App.java` | 修改 | Task 6 | 统一回测排序、交易日与快照隔离契约 |
| `src/main/java/com/cyberquant/valiant/tool/MinuteBarStore.java` | 修改 | Task 6 | 返回批次真实最大分钟元数据 |
| `src/test/java/com/cyberquant/valiant/tool/BarSessionCalendarTest.java` | 新建 | Task 6 | 多品种收盘时间测试 |
| `src/test/java/com/cyberquant/valiant/AppReplayTest.java` | 新建 | Task 6 | 回测排序、交易日与快照隔离测试 |
| `src/main/java/com/cyberquant/valiant/adapter/TdApi.java` | 修改 | Task 7 | 报单失败通知投递到自有有界串行执行器 |
| `src/main/java/com/cyberquant/valiant/utils/PostUtils.java` | 修改 | Task 7 | webhook 网络调用增加总超时 |
| `src/test/java/com/cyberquant/valiant/adapter/TdApiNotificationTest.java` | 新建 | Task 7 | 验证慢 webhook 不阻塞 CTP 回调侧投递 |

### 受影响接口

| 接口 | 变更类型 | 调用方 | 涉及任务 |
|------|---------|--------|---------|
| `App.start()` | 行为加固，保持签名 | 应用入口 | Task 1 |
| `App.stop()` | 新增进程级停止入口 | 应用入口/关闭钩子 | Task 1 |
| `AutoScheduler.schedule()` | 行为加固，保持签名 | `App.start()` | Task 1 |
| `AutoScheduler.shutdown()` | 新增资源释放接口 | `App.stop()` | Task 1 |
| `WebServer.init/destroy()` | 行为加固，保持签名 | `App.init/destroy()` | Task 1 |
| `RequestUtils.call/run/handleResponse()` | 内部实现重构，保持签名 | `MdApi`、`TdApi` | Task 2 |
| `TdApi.orderInsert()` | 明确 Future 完成路径，保持签名 | `Action` | Task 2 |
| `Dispatcher.dispatch()` | 保持签名，增加同合约 FIFO | `MdApi` | Task 3 |
| `Strategy.onBar/onBatch/onTick()` | 不改签名，收紧串行调用契约 | Strategy 实现 | Task 3 |
| `Dispatcher.healthSnapshot()` | 新增只读状态 | `MdApi`、运维检查 | Task 5 |
| `Dispatcher.healthSnapshot()` | 扩展合约级隔离状态 | `MdApi`、`RuntimeHealthService`、运维检查 | Task 8 |
| `Dispatcher.isSymbolBarReady(String)` | 行为加固，保持签名 | `MdApi.isTradingReady(String)` | Task 8 |
| `MdApi.isTradingReady(String)` | 新增只读状态 | `Action`、运维检查 | Task 5 |
| `Action.buyOpen/sellOpen()` | 保持签名，增加 fail-closed 前置校验 | Strategy | Task 5 |

### 构建系统变更

- 保持 JUnit 4.13.2；固定 Java 22 release、Surefire 3.2.5、POI 5.4.0，并升级 Lombok processor 以兼容当前构建 JDK。

## 风险与假设

| # | 描述 | 影响任务 | 假设/处理 |
|---|------|---------|----------|
| 1 | 日盘/夜盘之间需要保留跨会话调度器 | Task 1 | `App.destroy()` 仅销毁交易会话，`App.stop()` 才关闭调度器 |
| 2 | Strategy 的 `destroy()` 可能仍需查询 TD | Task 1 | 先停 Web/MD，Strategy 清理后再释放 TD API |
| 3 | 用户当前已删除旧 `AppTest` | Task 4 | 不恢复或覆盖该文件，新建独立测试类 |
| 4 | CTP 成功报单不保证触发 `OnRspOrderInsert` | Task 2 | 使用可关联的首个 `OnRtnOrder` 完成 Future，错误回调负责异常完成 |
| 5 | 高级别 bar 当前依赖分钟文件作为跨重启数据源 | Task 3 | 保留文件架构，只增加分钟写入完成屏障，不引入新存储模型 |
| 6 | 实盘模式必须在正确性与旧 CSV 投影兼容之间取舍 | Task 5 | 新增原子分钟日志作为权威数据源；旧 CSV 仅用于兼容读取，不再驱动实时高级别 Bar |
| 7 | 无法仅凭框架判断无成交与行情断档 | Task 5 | 以每合约最新有效 Tick 和连接状态控制开仓；Bar 保持无 Tick 不生成的现有语义 |
| 8 | 线上 JAR 含本地 `main` 尚未提交的累计成交额校验 | Task 8 | 在公共的候选级异常边界实现隔离，使累计成交量、累计成交额及后续同类校验均复用；上线前必须用对应线上源码或 JAR 反编译结果复核补丁适配 |

## 任务列表

### 任务 1: [x] 加固生命周期与错误通知路径
- 文件: `App.java`（修改）、`AutoScheduler.java`（修改）、`WebServer.java`（修改）、`PostUtils.java`（修改）
- 依赖: 无
- spec 映射: 1.1、2、3.1、3.2
- 说明: 明确调度器和 HTTP executor 的所有权，使任务异常、重复启停和组件清理失败均不会造成静默停摆或线程泄漏。
- context:
  - `App.java:start/init/destroy()` — 生命周期入口和组件编排
  - `AutoScheduler.java:schedule/scheduleTask()` — 日盘/夜盘周期调度
  - `WebServer.java:init/destroy()` — HTTP Server 与 executor 所有权
  - `PostUtils.java:feishuPost()` — TD 错误通知下游
  - `MdApi.java:destroy()` — 行情回调停止边界
  - `Strategy.java:destroy()` — Strategy 清理契约
- 验收标准:
  - [x] Java 22 下执行 `mvn -q -DskipTests compile` 返回 0
  - [x] 连续调用 `schedule()` 不增加重复周期任务
  - [x] 单次定时任务抛异常后，调度器仍可执行后续任务
  - [x] `App.destroy()` 中单个组件失败不阻断其他组件清理
  - [x] `WebServer.destroy()` 后其 executor 进入 shutdown 状态
  - [x] webhook 缺失时 `PostUtils.post()` 不抛异常且不发起 HTTP 请求
  - [x] Code Review PASS
- 子任务:
  - [x] 1.1: 为 `AutoScheduler` 增加幂等状态、任务异常保护和 `shutdown()`
  - [x] 1.2: 由 `App` 持有调度器，增加进程级 `stop()` 并隔离各组件销毁异常
  - [x] 1.3: 为 WebServer executor 建立显式所有权并在销毁时关闭
  - [x] 1.4: 修复 webhook 缺失及请求构造异常路径

### 任务 2: [x] 修复 CTP Future 生命周期
- 文件: `RequestUtils.java`（修改）、`TdApi.java`（修改）、`MdApi.java`（修改）
- 依赖: 无
- spec 映射: 1.1、2、3.1、3.2
- 说明: 以线程安全请求上下文替代静态 HashMap + 分离数据结构，统一成功、错误、超时和同步失败清理，并用 OrderRef 关联报单通知。
- context:
  - `RequestUtils.java:call/run/handleResponse()` — 请求注册和回调完成核心
  - `TdApi.java:orderInsert/OnRspOrderInsert/OnErrRtnOrderInsert/OnRtnOrder()` — 报单 Future 上下游
  - `MdApi.java` — 固定请求 ID 的行情登录与订阅调用方
- 验收标准:
  - [x] Java 22 下执行 `mvn -q -DskipTests compile` 返回 0
  - [x] 待处理请求注册表使用并发容器且响应聚合状态封装在单请求上下文中
  - [x] 成功、错误、超时、同步提交失败后待处理请求数均回到 0
  - [x] 报单首个可关联通知完成 Future，重复通知不重复完成也不记录错误级日志
  - [x] Code Review PASS
- 子任务:
  - [x] 2.1: 重构 RequestUtils 请求上下文与清理契约
  - [x] 2.2: 补齐 TdApi 报单成功和错误关联回调

### 任务 3: [x] 修复 bar 聚合与回调时序
- 文件: `Dispatcher.java`（修改）、`FileUtils.java`（修改）
- 依赖: 无
- spec 映射: 1.1、2、3.1、3.2
- 说明: 对同一合约建立 FIFO 执行，对同一 Strategy 串行回调；分钟写盘完成后再允许高级别聚合读取，并修正分钟归属时间。
- context:
  - `MdApi.java:OnRtnDepthMarketData()` — tick 上游
  - `Dispatcher.java:dispatch/onTick/mBarTask()` — tick 与分钟 bar 核心
  - `Dispatcher.java:m_5BarTask/hBarTask/tBarTask/dBarTask()` — 高级别聚合消费者
  - `Strategy.java:onTick/onBar/onBatch()` — 回调下游契约
- 验收标准:
  - [x] Java 22 下执行 `mvn -q -DskipTests compile` 返回 0
  - [x] 同一 symbol 的 tick 按 `dispatch()` 调用顺序进入 `onTick`
  - [x] 同一 Strategy 不会并发执行 tick/bar/batch 回调
  - [x] 同批次全部 `onBar` 完成后才调用 `onBatch`
  - [x] 分钟 bar 写盘任务全部完成后 `mBarTask()` 才返回
  - [x] 代表 10:59 行情的分钟 bar 时间归属 10:59，可进入 10 点小时 bar
  - [x] Code Review PASS
- 子任务:
  - [x] 3.1: 增加同合约 FIFO 调度和同 Strategy 串行锁
  - [x] 3.2: 收口 Strategy 批次回调顺序
  - [x] 3.3: 增加分钟写盘屏障并修正 bar 时间

### 任务 4: [x] 补充自动化测试
- 文件: `AutoSchedulerTest.java`（新建）、`WebServerTest.java`（新建）、`PostUtilsTest.java`（新建）、`RequestUtilsTest.java`（新建）、`DispatcherTest.java`（新建）
- 依赖: Task 1、Task 2、Task 3
- spec 映射: 2、3.1、3.2
- 说明: 使用独立单元测试验证生命周期、请求清理和行情时序，不恢复用户已删除的旧测试文件。
- context:
  - `AutoScheduler.java` — 被测调度状态与安全执行边界
  - `WebServer.java` — 被测 executor 生命周期
  - `PostUtils.java` — 被测空配置快速返回
  - `RequestUtils.java`、`TdApi.java` — 被测请求全路径清理
  - `Dispatcher.java` — 被测 FIFO、回调顺序和 bar 时间
  - `pom.xml` — JUnit 4 测试运行环境
- 验收标准:
  - [x] Java 22 下执行 `mvn clean test` 返回 0
  - [x] 测试覆盖生命周期五个场景、Future 四条完成路径、tick FIFO、Strategy 串行和分钟归属时间
  - [x] 当前工作区中 `src/test/java/com/cyberquant/AppTest.java` 保持删除状态
  - [x] 无新增编译 warning 或测试线程残留
- 子任务:
  - [x] 4.1: 编写生命周期与 webhook 测试
  - [x] 4.2: 编写 RequestUtils 请求生命周期测试
  - [x] 4.3: 编写 Dispatcher 时序测试
  - [x] 4.4: 执行 Java 22 全量测试并记录结果

### 任务 5: [x] 实盘行情与 Bar 管线加固
- 文件: `Tick.java`（修改）、`Bar.java`（修改）、`MinuteBarStore.java`（新建）、`Dispatcher.java`（修改）、`MdApi.java`（修改）、`Action.java`（修改）、`FileUtils.java`（修改）、实盘就绪测试（新增）
- 依赖: Task 1、Task 2、Task 3、Task 4
- spec 映射: 1.1、1.2、1.3、2、3.1、3.2
- 说明: 将行情与 Bar 链路升级为事件时间、可恢复、可观测且 fail-closed 的实盘管线，同时保持公开 Strategy 与交易动作签名兼容。
- context:
  - `MdApi.java:CtpTickCallback` — 行情连接、解析、重连和恢复入口
  - `Dispatcher.java:dispatch/mBarTask/dispatchBatch` — 事件记录、窗口关闭和 Strategy 事件流
  - `MinuteBarStore.java` — 分钟 Bar 原子幂等提交和重启恢复
  - `Action.java:buyOpen/sellOpen` — 数据降级后的风险边界
- 验收标准:
  - [x] Java 22 下执行 `mvn clean test` 返回 0（46 tests，0 failures/errors/skipped）
  - [x] 调度延迟 70/130 秒时逐自然分钟生成 Bar，不合并、不遗漏已有 Tick 窗口
  - [x] Tick、Bar、Batch 对每个 Strategy 使用统一有界 FIFO，回调异常隔离且不同 Strategy 可并行
  - [x] 非法、重复、迟到、累计量回退 Tick 不污染 Bar，并能从健康快照识别原因
  - [x] 分钟 Bar 原子幂等持久化，损坏数据严格失败，重启后恢复最后 Bar 和累计量
  - [x] 高级别 Bar 使用确定性时间并从内存/日志增量生成，不全量扫描历史目录
  - [x] CTP 断线后进入不可开仓状态，重连后重新登录和恢复期望订阅，首个新鲜 Tick 与完整分钟 Bar 后才恢复对应合约开仓
  - [x] 慢 Strategy、队列溢出、存储失败和行情静默均触发 fail-closed，平仓与撤单不受影响
  - [x] Code Review PASS（最终 P0=0、P1=0）
- 子任务:
  - [x] 5.1: 实现严格 Tick 解析、事件时间校验和数据快照
  - [x] 5.2: 实现事件时间分钟窗口和统一 Strategy FIFO
  - [x] 5.3: 实现原子分钟日志、增量高级别 Bar 与重启恢复
  - [x] 5.4: 实现 MdApi 恢复状态机和 Action 开仓保护
  - [x] 5.5: 补齐边界、故障注入和恢复测试

### 任务 6: [x] 修复实盘 Bar 交付与聚合关键风险
- 文件: `BarSessionCalendar.java`（新建）、`Dispatcher.java`（修改）、`Contract.java`（修改）、`App.java`（修改）、`MinuteBarStore.java`（修改）、专项测试（新增/修改）
- 依赖: Task 5
- spec 映射: 3.1、3.2
- 说明: 修复专项复核确认的资金安全风险，确保失败 checkpoint 不被越过、TAIL/DAY 使用合约级确定性截止点，并统一实时、恢复和回测分发契约。
- context:
  - `Dispatcher.java:runMinuteBarCycle/BatchAcknowledgement` — 分钟批次和交付水位
  - `Dispatcher.java:runTradingDayAggregate/replayClosedTradingDayAggregates` — TAIL/DAY 生成与恢复
  - `MinuteBarStore.java:latestStoredMinute` — WAL 恢复元数据
  - `App.java:replay` — 回测回调契约
- 验收标准:
  - [x] Java 22 下 Bar 专项测试和全量测试通过
  - [x] 较早分钟回调失败后，较晚分钟不得推进同一交付流 checkpoint
  - [x] TAIL/DAY 按合约收盘时间生成，15:15 品种不在 15:00 提前完成
  - [x] TAIL readiness 持久化合约级截止点，恢复重建内容与实时一致
  - [x] 实时、恢复和回测均按交易日、分钟、symbol 确定性分批
  - [x] 零累计量基线、低于 1 的合法价格和共享可变 Bar 均有回归测试
  - [x] Code Review PASS
- 子任务:
  - [x] 6.1: 实现连续交付水位和失败流阻断
  - [x] 6.2: 实现合约交易时段与确定性 TAIL/DAY cutoff
  - [x] 6.3: 统一实时、恢复和回测分发契约
  - [x] 6.4: 修复累计量基线、价格校验和共享状态并发边界
  - [x] 6.5: 补充故障注入、跨品种和回测一致性测试

### 任务 7: [x] 移除 CTP 回调中的同步 webhook
- 文件: `TdApi.java`（修改）、`PostUtils.java`（修改）、`TdApiNotificationTest.java`（新增）
- 依赖: Task 2
- spec 映射: 1.2、3.1、3.2
- 说明: 报单错误回调只复制通知所需字段并非阻塞投递，避免 webhook 网络延迟阻塞同一 TD API 实例的后续回调。
- context:
  - `TdApi.java:OnErrRtnOrderInsert()` — CTP 报单错误串行回调
  - `PostUtils.java:orderFail/feishuPost()` — webhook 同步网络调用
- 验收标准:
  - [x] 慢 webhook 不阻塞报单错误回调侧通知投递
  - [x] 通知执行器有界、单线程有序且由 TdApi 销毁
  - [x] webhook HTTP 调用具有总超时，队列拒绝有明确日志
  - [x] Java 22 专项测试和全量测试通过
  - [x] Code Review PASS
- 子任务:
  - [x] 7.1: 增加 TdApi 自有的有界通知执行器和安全关闭
  - [x] 7.2: 为 webhook 设置总超时并保持异常隔离
  - [x] 7.3: 增加慢 webhook 非阻塞回归测试

### 任务 8: [ ] 隔离单合约行情异常并保持其他合约连续运行
- 文件: `src/main/java/com/cyberquant/valiant/tool/Dispatcher.java`（修改）、`src/test/java/com/cyberquant/valiant/tool/DispatcherLivePipelineTest.java`（修改）
- 依赖: Task 5、Task 6
- spec 映射: 2、3.1、3.2
- 说明: 将行情数据不变量失败从整批异常边界下沉到 `(tradingDay, symbol, minuteStart)` 候选边界。异常 Tick 或分钟只关闭对应合约的开仓就绪并记录原因；同批其他合约继续持久化、提交和回调，受影响合约在下一根完整分钟 Bar 成功提交后恢复。存储、队列和回调等系统级失败仍保持全局 fail-closed。
- context:
  - `Dispatcher.java:acceptTick()/recordTick()` — 上游 Tick 校验、迟到和累计量回退处理
  - `Dispatcher.java:runMinuteBarCycle()/buildMinuteBars()` — 直接修改目标，当前整批失败会调用 `markPipelineUnhealthy()`
  - `Dispatcher.java:commitMinuteBars()/isSymbolBarReady()` — 成功提交、合约恢复和开仓就绪下游
  - `Dispatcher.java:healthSnapshot()` — 全局健康与合约级异常可观测性
  - `MdApi.java:isTradingReady(String)` — 合约开仓保护调用方，保持接口不变
  - `MinuteBarStore.java:persistAll()` — 仍需全局 fail-closed 的系统级持久化边界
- 验收标准:
  - [ ] Java 22 下执行 `mvn -q -DskipTests compile` 返回 0
  - [ ] 同一自然分钟内合约 A 构建失败时，合约 B 的分钟 Bar 仍写入权威日志并完成 `onBar/onBatch`
  - [ ] 合约 A 的失败分钟不持久化、不回调、不伪造累计值，且 `isSymbolBarReady(A)` 返回 false
  - [ ] 合约 A 下一根完整分钟成功持久化后 `isSymbolBarReady(A)` 返回 true
  - [ ] 合约级异常不会令 `healthSnapshot().pipelineHealthy()` 或全局 `healthy()` 变为 false，快照可查询失败计数、合约和原因
  - [ ] `MinuteBarStore.persistAll()` 失败仍令存储健康状态失败并阻止全局开仓
  - [ ] 执行 `mvn -q -Dtest=DispatcherLivePipelineTest test` 和 `mvn -q test` 返回 0
  - [ ] 执行 `format-check.py --git-diff` 返回 0
  - [ ] Code Review PASS
- 子任务:
  - [ ] 8.1: 定义合约级失败状态、计数、日志和健康快照投影
  - [ ] 8.2: 将 Tick 序列异常从全局熔断改为合约级拒绝与临时不可用
  - [ ] 8.3: 将分钟批次构建改为逐候选隔离，分别提交成功候选并清理失败窗口
  - [ ] 8.4: 成功提交下一完整分钟后恢复合约开仓就绪
  - [ ] 8.5: 增加混合成功/失败、恢复和系统级持久化失败回归测试

### 外部实盘上线门禁（不属于本地代码完成条件）

- [ ] 使用独立行情源进行 golden-bar 对账
- [ ] 完成 24–72 小时连续运行与断网、磁盘故障演练
- [ ] 完成至少 5 个完整交易日 SimNow/影子运行，确认 Strategy 幂等键和运维告警

## Spec 覆盖映射

| Spec 章节 | 任务 | 说明 |
|-----------|------|------|
| 1.1 | Task 1, 2, 3 | 对应生命周期、Future 和 bar 时序故障 |
| 1.2 | Task 1, 2, 3, 7 | 对应三条现有调用链和 TD 错误通知路径 |
| 1.3 | Task 1, 2, 3, 4 | 对应跨日、请求并发和行情回调场景 |
| 2 | Task 1, 2, 3, 4, 5, 6, 7, 8 | 实现并验证全部修复目标与实盘准入保护 |
| 2.1 | 无 | 非目标仅保留鉴权、offset 等其他审查问题 |
| 3.1 | Task 1, 2, 3, 4, 5, 6, 7, 8 | 覆盖全部功能性需求及行为测试 |
| 3.2 | Task 1, 2, 3, 4, 5, 6, 7, 8 | 覆盖 Java 22、线程、并发、恢复、合约级隔离和实盘准入约束 |
