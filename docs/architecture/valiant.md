# Valiant 架构与重构方案

[打开五页矢量架构图](valiant-diagrams.pdf)。第 2 页标出各组件现在的职责，第 5 页给出 App 停止交易时的资源释放顺序。

策略应用只需要选择配置、注册策略和启动。进程可以跨交易时段运行。**`App.start/stop` 控制进程内的服务，`AutoScheduler` 按时段调用同一 `App` 的 `init/destroy`。** 实盘的 MD、TD、Action 和交易 HTTP 由 App 直接创建、持有和释放。行情热路径需要另一组关于时序和延迟的验证，见文末实施顺序。

```java
App app = App.useConfig("sar");
app.addStrategy(new SarStrategy());
app.start();
```

## 1. 重构前，谁在做什么

本次梳理以 2026-12-07 的工作树为起点，包含上一轮尚未提交的配置调整。当时 73 个生产 Java 文件中，`App` 有 752 行，`Dispatcher` 有 1,940 行，`TdApi` 有 1,299 行。沿 `App.init()` 的两个分支，仍能一路走到 CTP 登录、HTTP 监听、历史文件加载、逐根 Bar 的策略回调和回测期末平仓。一个典型维护问题是修改停机逻辑时，还必须判断两个 HTTP 服务各活多久、策略队列是否排空、`Action` 是否仍被回调使用。

```mermaid
flowchart TD
    Caller["策略应用"] --> App["App"]
    App --> Sched["AutoScheduler"]
    Sched -->|"按时段 init / destroy"| App
    App --> Mgmt["管理 HTTP 与健康服务"]
    App -->|"实盘"| Live["MdApi / TdApi / Action"]
    App -->|"回测"| Sim["历史文件 / TestAction"]
    App --> Http["交易 HTTP"]
    Live --> Disp["Dispatcher"]
    Disp --> St["已注册的 Strategy"]
    Sim --> St
    Http --> Live
```

| 代码区域 | 负责的业务及依赖 |
| --- | --- |
| `App`、`Strategy`、`Action` | 应用入口、策略回调约定和交易操作。策略与交易 HTTP 共享当前会话的 Action。 |
| `adapter`、`constants/Ctp` | MD 行情和 TD 交易各有一个 SPI、连接状态和恢复流程。这里负责 CTP 字段转换、请求响应、经纪商回报与本地引用匹配。 |
| `tool` | 包中存在几种角色。AutoScheduler 触发会话切换。Dispatcher 按 BarSessionCalendar 的交易时段规则聚合行情，负责分钟落盘与策略交付。AccountHolder 和 TimeoutCanceller 是可配置的会话工具。DataCollector、LatestCollector 本身实现 Strategy。 |
| `web`、`management` | WebApiServer 统一提供 HTTP 监听和关闭。交易端点执行白名单内的 Action。管理端点处理健康、配置修订和日志，具有不同的端口、令牌与生命周期。 |
| `type`、`utils`、`logging` | Tick、Bar、Order、Trade 等是可变数据，分发时复制。合约缓存、时间转换、历史文件与测试行情数据服务于具体调用链。审计日志、MDC 与 Webhook 提供运行记录和通知。 |

源码入口见 [App](../../src/main/java/com/cyberquant/valiant/App.java)、[Strategy](../../src/main/java/com/cyberquant/valiant/Strategy.java)、[实盘适配器](../../src/main/java/com/cyberquant/valiant/adapter)、[交易端点](../../src/main/java/com/cyberquant/valiant/web/TradingWebApi.java)、[管理端点](../../src/main/java/com/cyberquant/valiant/management/ManagementWebApi.java)。

## 2. 当前实现与职责边界

交易时段结束后，应用仍需响应健康查询和配置修复。App 通过 `start/stop` 管理进程服务，通过 `init/destroy` 切换交易状态并释放实盘依赖。管理 HTTP、健康和通知归 `AppManagement`。实盘策略共享当前交易时段的 `Action`；回测由 `BarReplay` 按轮次创建模拟账户，同一轮的策略共享该账户。

```mermaid
flowchart TD
    Client["策略应用"] --> Entry["App"]
    Entry --> Config["AppConfig"]
    Entry -->|"start / stop"| Management["AppManagement：管理 HTTP、健康、通知"]
    Entry -->|"start / stop"| Timer["AutoScheduler"]
    Timer -->|"按时段调用 init / destroy"| Entry
    Entry -->|"real，直接持有和释放"| Live["MD / TD、Action、交易 HTTP"]
    Entry -->|"test，运行历史回测"| Replay["BarReplay"]
    Live -->|"MD 持有"| D["Dispatcher"]
    D --> Port["Strategy 回调"]
    Replay -->|"历史 Bar，使用本轮 TestAction"| Port
    Management -.->|"读取运行快照"| Live
```

| 维护入口 | 负责的行为 |
| --- | --- |
| `App.start/stop` | 启动管理 HTTP 和调度器。进程停止时禁止再次启动，关闭调度器，发起交易资源清理，并关闭管理 HTTP 和本 App 的通知队列。 |
| `App.init/destroy` | 实盘初始化 MD、TD 和 Action，初始化策略及工具，再开放事件分发和交易 HTTP。销毁时先关闭交易 HTTP、排空行情回调，随后释放策略、工具和 TD，并清空 Action。同一个 App 注册的多个策略共享交易资源。 |
| `AppConfig` | 集中解析启动配置、实例标识、默认值与校验。内存入口使用调用方的 JSONObject。外置入口读取实例文件，缺失时使用模板初始化。 |
| `AppManagement` | 持有本 App 的健康状态、管理 HTTP 和 WebhookNotifier。管理端点可选，休市期间仍可查询健康和发送通知。健康查询无需取得 App 启停的长锁。 |
| `BarReplay` | 在回测模式中由 App 调用，每轮创建模拟账户并清空上轮交易日和模拟时间，按交易日和时间分批，向策略分发独立的 Bar 副本并处理尾部持仓。 |

通知队列随 App 跨时段使用。策略可以调用 `app.webhookNotifier().notify(...)`，返回值表示是否入队。价格提醒策略据此决定是否记录告警成功，直接删除入口会破坏已有调用方。TD 的拒单、成交、断线以及超时撤单工具都向所属 App 的同一队列投递，由工作线程发送 HTTP。队列满时立即返回失败并记录错误。参见 [通知实现](../../src/main/java/com/cyberquant/valiant/utils/WebhookNotifier.java)、[通知生命周期回归](../../src/test/java/com/cyberquant/valiant/AppNotificationTest.java)。

对应实现见 [App](../../src/main/java/com/cyberquant/valiant/App.java)、[AutoScheduler](../../src/main/java/com/cyberquant/valiant/tool/AutoScheduler.java)、[AppConfig](../../src/main/java/com/cyberquant/valiant/AppConfig.java)、[AppManagement](../../src/main/java/com/cyberquant/valiant/AppManagement.java)、[BarReplay](../../src/main/java/com/cyberquant/valiant/BarReplay.java)。

外置配置位于 `~/.valiant/instance/<instanceId>/config/appConfig.json`。管理接口写入、回滚后更新磁盘版本。健康快照同时呈现已加载版本与磁盘版本。已存在但解析失败的文件可保留版本用于修复，正常交易启动受到阻止。分钟日志使用 `~/.valiant/<appName>/data/mBar/journal`，这两个名字的作用域不同。仅设置不同的 `instanceId` 无法隔离所有运行文件。参见 [配置存储](../../src/main/java/com/cyberquant/valiant/management/ConfigStore.java)、[运行快照](../../src/main/java/com/cyberquant/valiant/management/RuntimeHealthSnapshot.java)、[Dispatcher.defaultBarDirectory](../../src/main/java/com/cyberquant/valiant/tool/Dispatcher.java)。

管理端点汇总各组件状态。每次开仓仍在真实报单路径重新检查 MD 和 TD。策略清错后重新观测 TD 就绪状态。跨过会话终止时刻的健康查询会丢弃旧观测。参见 [策略健康与并发停机回归](../../src/test/java/com/cyberquant/valiant/StrategyHealthReportingTest.java)。

## 3. 实盘行情、分钟日志和策略交付

原始输入是 **CTP 行情快照**。MD 与 TD 各自的 SPI 回调在同一实例内串行。两个实例、Bar 定时器、策略执行器与会话线程之间可以并发。图中实线表示业务先后，磁盘写成功是策略消费分钟 Bar 的前提。

```mermaid
flowchart TD
    Md["MD SPI 行情快照"] --> D["Dispatcher 接收与排序约束"]
    Td["TD SPI 委托和成交"] --> D
    D -->|"Tick / Order / Trade"| Q["每个策略独立的有界 FIFO"]
    D -->|"参与聚合的 Tick"| Win["合约分钟窗口"]
    Clock["Bar 定时器"] --> Win
    Win -->|"关闭窗口并组批"| Disk[("分钟 Bar 文件")]
    Disk -->|"写成功，再交付 Bar"| Q
    Q -->|"onBar 后 onBatch"| Strategy["各策略独立处理"]
    Strategy -->|"全部确认成功"| CP["推进交付检查点"]
    CP -.->|"下次恢复时确定起点"| D
```

- 分钟周期使用半开区间 `[barStart, barEnd)`。启动时残缺的窗口有单独处理。识别为 `Product.OPTION` 的期权只投递 Tick，不生成分钟 Bar。默认行情只启动 Dispatcher。旧的 RenkoDispatcher 仅供显式调用。
- 定时器先为分钟批次预留策略队列位置，再写分钟日志。写成功后才兑现预留的回调。某个策略抛错或存储失败会降级，后续成功的批次不能越过失败的交付检查点。崩溃后已交付、尚未写检查点的一批可能再送达，策略需按交易日、合约、周期、Bar 时间做幂等。
- MD 持有 Dispatcher。从它所属的 App 读取策略列表、分钟目录、交易日和 Tick 时效阈值。郑商所快照使用同一 App 的交易日校正。两个策略订阅同一流时，各自收到一份已确认落盘的分钟数据。
- 图中不同策略可以独立推进，同一策略内按入队顺序接收事件。启动时的 `onContract` 由 TD 加载合约时直接调用，早于策略的 `init`。跨 MD、TD 两条流的入队顺序不能还原交易所层面的全局因果顺序。

实现与用例见 [Dispatcher](../../src/main/java/com/cyberquant/valiant/tool/Dispatcher.java)、[分钟文件格式](../../src/main/java/com/cyberquant/valiant/tool/BarFiles.java)、[旧文件重启补发回归](../../src/test/java/com/cyberquant/valiant/tool/DispatcherFileCompatibilityTest.java)、[DispatcherLivePipelineTest](../../src/test/java/com/cyberquant/valiant/tool/DispatcherLivePipelineTest.java)。

## 4. 谁可以报单，回报归谁

```mermaid
sequenceDiagram
    participant S as 已注册策略
    participant A as Action
    participant T as TdApi
    participant D as MdApi 与 Dispatcher
    participant B as CTP 交易前置
    S->>A: 开仓请求
    A->>T: 初步检查并提交
    T->>D: 最终提交边界检查行情与分发状态
    alt 就绪
        D->>T: 允许执行原生报单回调
        T->>B: ReqOrderInsert
        B-->>T: 委托或成交回报
        T->>D: 投递回报
        D-->>S: 广播回报的独立副本
    else 状态异常
        D-->>T: 阻止开仓
    end
```

图以单个策略发起开仓为例，交易 HTTP 的白名单方法进入同一个 Action。原生报单由 TD 执行，MD/Dispatcher 保护函数包住实际 `ReqOrderInsert` 调用。开仓要同时满足 TD 已准备好交付事件、目标合约订阅与行情新鲜度满足条件，以及 Dispatcher 健康。当前合约检查还要求当天已恢复或生成至少一个完整分钟 Bar。期权仅收 Tick 与这个条件存在冲突，需单独确定期权就绪契约。平仓走 TD 的就绪检查，未套用开仓的行情条件。参见 [Action](../../src/main/java/com/cyberquant/valiant/Action.java)、[TdApi.executeWithTradingGuard](../../src/main/java/com/cyberquant/valiant/adapter/TdApi.java)、[MdApi.isTradingReady](../../src/main/java/com/cyberquant/valiant/adapter/MdApi.java)。

TD 对账期间暂存委托和成交回报，开始分发时按顺序释放。Dispatcher 为每个策略保存独立的待处理回调，这两处队列各自保护不同的顺序。拒单的 Webhook 直接投递到通知器自己的队列。

一个账户下的多个策略共享账户与经纪商会话。委托、成交通过队列广播。交易时段内，AccountHolder 的定时刷新和 TimeoutCanceller 的延迟撤单使用所属 App 的交易连接。有 AccountHolder 时，适用的已确认成交更新账户缓存，经纪商快照用于对账。`isLocal` 表示 TD 识别为当前会话的单，策略仍需匹配自己的 OrderRef、处理未知回报并控制资金占用。单策略有序与跨策略持仓隔离是两个独立的验收项。参见 [AccountHolder](../../src/main/java/com/cyberquant/valiant/tool/AccountHolder.java)、[订单归属测试](../../src/test/java/com/cyberquant/valiant/adapter/TdApiOrderOwnershipTest.java)。

## 5. 停机顺序及失败分支

```mermaid
flowchart TD
    End["App.destroy 或 App.stop"] --> H["停止交易 HTTP"]
    H -->|"处理器已退出"| M["停止 MD 并排空策略回调"]
    H -->|"仍有处理器"| WH["保留交易依赖，等待 HTTP 结束"]
    WH -->|"确认结束"| M
    M -->|"已排空"| Down["销毁策略、Tool、TD，清空 Action"]
    M -->|"仍有回调"| WM["保留策略、Tool、TD 与 Action"]
    WM -->|"确认排空"| Down
    Down -->|"正常时段结束"| Idle["休眠，保留管理服务与通知"]
    Down -->|"进程停止或延迟收尾"| Stop["标记交易已停止"]
```

申请销毁的线程可能正处于策略回调或 HTTP 处理器中。此时将资源回收交给独立协调线程，避免等待自身退出。超时后进入禁止重新启动会话的状态，依赖保留到退出通知到达。图表示资源释放的依赖关系。进程级停止请求会先禁止新的定时启动，管理 HTTP 随停机请求关闭。若交易回调尚在排空，通知队列继续接收尾部成交和拒单，工具与 TD 释放后再关闭。应覆盖重复 `destroy/stop`、初始化中途失败、回调中销毁、超时后再次请求停止。参见 [AutoScheduler](../../src/main/java/com/cyberquant/valiant/tool/AutoScheduler.java)、[延迟销毁回归](../../src/test/java/com/cyberquant/valiant/tool/AutoSchedulerTest.java)、[App 生命周期测试](../../src/test/java/com/cyberquant/valiant/AppLifecycleTest.java)、[管理生命周期测试](../../src/test/java/com/cyberquant/valiant/AppManagementLifecycleTest.java)。

## 6. 实盘补发与历史回测

| | 实盘交付恢复 | 历史策略回测 |
| --- | --- | --- |
| 输入与目的 | Dispatcher 读取分钟批次文件和交付检查点，重送尚未确认的已完成 Bar | FileUtils 读取指定粒度的历史 Bar，按交易日与时间组织输入，使用模拟账户运行策略 |
| 顺序与状态 | 按交易日恢复，重送未确认批次，成功后恢复实时管线 | 同批按合约排序。在每个策略内先调用各 Bar 的 `onBar`，再调用 `onBatch`。模拟时钟与交易日随批次推进 |
| 失败与成交 | 消费失败阻止检查点越过失败批次，真实成交来自 TD | 回调异常中断回测。TestAction 的模拟买卖按调用价记账，末尾使用合约最后一根 Bar 收盘价处理余仓 |

仅有 OHLC 时无法知道 Bar 内高低点顺序或真实可成交报价。完成形状的信号最早在 `barEnd` 可用，基于 OHLC 的成交假设应落在紧邻下一根 Bar 并声明可达性限制。现有回测还从外部表格装载合约参数，历史可复现性依赖该数据版本。拆开代码不会改变撮合模型。参见 [TestAction](../../src/main/java/com/cyberquant/valiant/TestAction.java)、[TestUtils](../../src/main/java/com/cyberquant/valiant/utils/TestUtils.java)、[回放隔离测试](../../src/test/java/com/cyberquant/valiant/AppReplayTest.java)。

## 7. 概念与命名核对

| 代码中出现的名称 | 统一后的使用方式 |
| --- | --- |
| `MinuteBarStore` | 实盘分钟 Bar 的落盘、补发和确认归 `Dispatcher`。包内 `BarFiles` 只读写批次和检查点。原公开类已标记废弃，六个方法仅转调，供已编译的调用方继续使用。 |
| 实盘 replay、回测 replay | 实盘补发与正常交付按同一规则组批，一分钟一批，批内按合约排序。`BarReplay` 专指使用历史行情和模拟账户的回测。 |
| `PositionDetail_`、`PositionDetail` | 实盘与回测统一用 `PositionDetail`。回测按开仓先后扣减每笔剩余手数，用该笔开仓价计算盈亏。 |
| `Interval`、`BarType` | Bar 类型用 `BarType`。固定分钟和小时使用窗口起点，`TAIL` 和 `DAY` 使用交易日零点作标签。旧 `Interval` 仅供兼容。 |
| `WebServer`、`WebApiServer` | HTTP 监听统一由 `WebApiServer` 承担。已废弃的 `WebServer` 只包装交易端点。 |
| `RenkoDispatcher`、`Dispatcher` | 默认实盘只创建 `Dispatcher`。旧 Renko 实现会先覆盖上一笔 Tick 再取比较价，显式使用该算法前仍需修正价格触发条件。 |
| `App.init/destroy`、`App.start/stop` | 前者按时段初始化和释放交易资源，后者启停调度器与管理服务。`continueAfterTermination` 登记异步回调，待处理器退出后继续清理。 |
| `Action.requireTdApiForQuery`、`requireTdApiForOrder` | 查询要求 TD 登录、结算确认和对账完成。报撤单还须启用策略回报分发。开仓在提交时额外检查目标合约行情。 |
| `App.webhookNotifier()`、`PostUtils` | 前者供策略使用当前实例的通知器。后者保留旧的静态调用方式。框架自己的回调直接使用所属 App。 |
| `AppManagement.markActive` | 标记 App 初始化完成。`lifecycle_ready` 通知也据此显示“应用初始化完成”。策略错误保留在健康端点，实际下单时由 MD、TD 检查交易就绪条件。 |
| `BarReplay.loadBars`、`loadContractsAndNotifyStrategies` | 前者读取历史 Bar，后者获取合约参数、更新缓存并调用策略的 `onContract`。之后才执行策略 `init`，再开始回测。 |
| `pattern`、`orderTimeOut`、`refreshPeriod` | 对外沿用这些配置键。代码中对应 `runMode()`、`orderCancelTimeoutSeconds()`、`accountRefreshIntervalSeconds()`，后两项按秒计。 |
| `ReplayGuard`、`IdempotencyCache` | 前者检查 HTTP 请求的时间戳，后者校验幂等键和请求指纹。两者均与历史行情回放无关。 |

分钟批次沿用现有交易日目录、V2/V3 读取格式和检查点名称。一次写入中，同一交易日、合约和分钟的相同数据只提交一份，同键内容冲突会在该交易日的批次落盘前失败。新旧版本可以互读正常生成的批次文件，无需迁移目录。

## 后续实施顺序与验收

| 次序 | 已定位的问题 | 改动边界与验收条件 |
| --- | --- | --- |
| 本轮 · App 生命周期 | App 直接拥有交易资源，管理 HTTP、健康状态和通知归 AppManagement，历史行情回测归 BarReplay | 上层入口与注册方式兼容。对比重构前测试结果，并额外核对初始化失败、旧回调退出前依赖仍有效、多策略共享同一 Action、回测副本隔离。 |
| 下一步 · CTP 行情入口 | `OnRtnDepthMarketData → prepareTradingDay` 在首次遇到交易日时可读取磁盘并等待历史交付。`acceptTick` 还会再次准备交易日。普通分钟流的去重扫描当前窗口，运行时间随快照数量增加。 | 把交易日准备与磁盘恢复移交给有界、保序执行器。恢复中、队满、连接代际已变时禁止开仓并能观测原因。覆盖慢磁盘、慢策略、饱和、换日和重连交叉。在同样输入速率下对比 SPI P99、队深和异常计数。行情换日路径尚无延迟实测。 |
| 随后 · 数据顺序与投递 | `recordTick` 拒绝倒退时间。期权以及已关闭窗口的快照可先走 tick-only 分支。Dispatcher 同时负责接收、聚合、交付确认和恢复，修改一处容易改变另一处语义。 | 先用测试明确首张快照、同时间戳不同快照、已完成分钟和同合约时间倒退，再移动投递或聚合代码。保留每策略 FIFO、落盘优先、重新交付和饱和处理。 |
| 随后 · TD 成交回报 | TD 回调可在事件锁内调用 AccountHolder.applyTrade。它同步遍历持仓或明细，还会与经纪商快照对账争用账户锁。 | 在 TD 保序、有界的处理边界里维护账户状态和策略回报先后。检验同一成交不会双计、对账与增量交错后持仓正确、拥塞时禁止新报单。 |
| 按业务需要 · 回测与多策略 | 同一 App 的连续回测已按轮次重建账户。合约缓存、模拟时钟与基础日志上下文仍由 JVM 共享。实盘共用账户缺少策略级持仓账本。历史输入的时间标签与成交价口径也依赖调用方。 | 顺序重跑已验证初始资金、持仓和成交编号。并行回测及历史合约参数的可复现性仍需单独验证。新增共享账户策略前，验证交叉 OrderRef、未知成交、重连对账与总资金预算。 |

## 本轮验证

JDK 22 离线 Maven 全量测试从空构建目录启动。原提交 126 项，通过 100 项，回环端口权限报错 24 项，CTP 原生库加载报错 2 项。最终工作树 148 项，通过 125 项，21 项受同一端口权限限制，2 项受本机 CTP 原生库限制，断言失败 0 项。将这 23 项按用例名排除后，另起空构建目录复跑 125 项，全部通过。本轮将三项 Webhook 测试改为通过 OkHttp 内存传输，覆盖阻塞响应、重试与队列饱和，无需开启端口。

新增回归覆盖实盘组件取错 App、收市休眠后保留通知、延迟停机期间投递最后一条通知，以及连续两轮回测的资金、持仓和成交编号。用价格提醒策略已编译的类直接调用新版框架，验证启动后返回入队成功、停机后返回失败。测试使用本地替身，未连接 CTP 前置。请求超时用例曾在原实现和重构中出现同一时序差异，超时 Future 完成时，清除待处理请求的回调可能尚未结束。

拒单回调另外用 JDK 22、内存日志、CTP 字段替身和阻塞的 HTTP 拦截器做了采样。每种情况串行调用 4,096 次，Java 拒单回调 P99 在队列有空间时为 7.92 μs，满队时为 14.04 μs。直接调用满队通知接口的 P99 为 7.46 μs，4,096 次均在工作线程释放前返回失败。峰值队深 256/256。该采样只计 Java 拒单回调和入队，不含 CTP 原生过桥、实际磁盘日志或行情换日。

回归覆盖了同一会话多策略共享 Action、下一场重建 Action、初始化异常的清理与重试、策略在初始化中请求停机、外部重复 stop 的等待行为、回调退出前的依赖保留，以及回测批次的顺序与副本隔离。用普通文件占住批次目录触发真实写盘失败，验证策略收到零条且交付检查点未创建。另用旧版生成的分钟批次和检查点连续启动两次，验证两个策略首次均只收到未确认的第二分钟，第二次启动均收到零条。旧版编译的调用程序也已验证可直接使用新版兼容入口。
