# Bar 聚合等价性与盘中路径信息边界

## 问题

在 K 线形态、非时间 Bar 和多周期策略研究中，容易把两类问题混在一起：

1. 已完成 Bar 的最终 OHLC 形状是否能够由低周期 Bar 准确聚合；
2. Bar 内部的价格运行顺序、成交分布和盘口变化是否仍然可恢复。

前者在满足条件时可以无损聚合，后者通常必须使用 Tick 或逐笔数据。若不明确区分，会把形态级结论错误外推为微观结构结论。

## 触发条件

- 从 1 分钟 Bar 生成 5/15 分钟 Bar；
- 研究 Pin Bar、锤头线、吞没等蜡烛图形态；
- 构造 Range、Renko、Volume、Dollar、Volatility 或 Imbalance Bar；
- 使用影线、价格拒绝、主动买卖量或盘口状态作为策略特征；
- 对非时间 Bar 做回测、重放或实盘接入。

## 解决方案

### 1. 先声明信号层级

每项研究必须标记为以下一种：

- **形状级信号**：只依赖已完成 Bar 的 `open/high/low/close`，例如标准 Pin Bar 的实体、影线和收盘位置比例；
- **路径级信号**：依赖 Bar 内事件顺序和时间，例如极值何时出现、多久回到实体区、是否多次测试；
- **微观结构信号**：依赖成交和盘口，例如极值附近成交量、买卖价差、排队量、近似主动买卖量。

### 2. 固定周期 OHLC 的无损聚合条件

当低周期 Bar 完整、时间边界一致、价格口径一致时：

```text
higher.open  = first(lower.open)
higher.high  = max(lower.high)
higher.low   = min(lower.low)
higher.close = last(lower.close)
```

因此，标准的完成态 Pin Bar 从完整 1 分钟 OHLC 聚合成 5 分钟 OHLC，与从同一价格流直接生成 5 分钟 OHLC 等价。

等价性不成立或需要重新核验的情况包括：

- 低周期 Bar 缺失、重复或跨越交易时段边界；
- 上下游分别使用成交价、中间价、买一/卖一等不同价格口径；
- 开闭区间定义不同，边界 Tick 被分到不同 Bar；
- 异常 Tick 的清洗规则不同；
- 使用未完成 Bar 或对历史 Bar 进行回填、修订。

### 3. 分钟 OHLC 无法恢复的信息

分钟 OHLC 不能可靠推断：

- 最高价和最低价出现的先后顺序；
- 极值出现于 Bar 的第几秒；
- 从极值回到实体区域所需时间；
- 极值附近停留时间及重复触碰次数；
- 影线区域成交量和成交方向；
- 极值时的盘口价差、深度和流动性；
- 同一根分钟 Bar 内止盈与止损谁先触发。

涉及以上字段时，必须使用 Tick/逐笔数据，并在一分钟 OHLC 无法判断触发顺序时采用保守规则或明确标记不可判定。

### 4. CTP 数据限制

CTP 深度行情通常是定时快照，不是逐笔成交明细。一帧内可能聚合多笔成交：

- OHLC、极值时间和快照级拒绝速度可以基于最新价序列计算；
- 成交量可由累计成交量差分近似分配；
- 主动买卖方向只能结合最新价、买一卖一或 tick rule 近似推断；
- 不得把近似的 signed volume 描述为真实逐笔 order flow。

### 5. 非时间 Bar 的因果要求

- 只在阈值实际达到后关闭并发布 Bar；
- 策略不得读取正在形成中的最终 high/low/close；
- Range/Renko 必须定义跳价跨越多个阈值时的建砖规则；
- Volume/Dollar/Volatility 阈值只能由信号时点前的数据估计；
- 历史回测和实盘使用相同的边界、清洗、阈值更新及重启恢复逻辑。

## 校验方式

在有 Tick 与低周期 Bar 重叠的数据区间执行：

1. 使用统一交易时段和边界规则，从 Tick 直接生成目标周期 Bar；
2. 从低周期 Bar 聚合相同目标周期；
3. 按 `tradingDay + symbol + barStart` 对齐；
4. 比较 OHLC；需要时再比较 volume、turnover、openInterest 和 tickCount；
5. 报告总 Bar 数、匹配键数量、各字段不一致数量和样例；
6. 任一 OHLC 不一致时，先定位数据缺失、边界、价格口径或清洗差异，再进行策略研究。

已验证示例：2026-05-15 的 IM2606 共 48 根 5 分钟 Bar，Tick 直接聚合、1 分钟逐级聚合与保存的 5 分钟 OHLC 全部一致；2026 年 5 月 18 个交易日的主力合约 3,456 根 5 分钟 Bar，1 分钟逐级聚合与保存结果的 OHLC、volume、turnover、openInterest、tickCount 均无差异。

## 关联文档

- `AGENTS.md`：项目级 Bar 研究强制规则。
- `com.cyberquant.valiant.tool.Dispatcher`：时间 Bar 分发逻辑。
- `com.cyberquant.valiant.tool.RenkoDispatcher`：价格变化 Bar 分发逻辑。
