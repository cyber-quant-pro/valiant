# Tasks 2～4 Code Review

- 状态：PASS
- P0：0
- P1：0
- 审查维度：接口兼容、鉴权与幂等、Server 隔离、生命周期、健康状态、敏感信息、SAR 集成
- 审查方式：两个独立 reviewer 审查，阻断问题修复后定向复审

## 已关闭问题

- Trading 和 Management 使用独立 loopback Server、有界线程池、端口、Token 与生命周期。
- 写接口使用时间戳、幂等键和版本指纹；请求重试返回原结果，复用错误指纹返回 409。
- Trading 内部错误不再向客户端泄露底层异常正文。
- 健康刷新在服务内部原子判断生命周期，避免旧行情观察覆盖 DESTROYING/ERROR。
- runtime/config 观察故障分源记录并可在后续成功观察后恢复。
- 未知交易时段配置进入 ERROR；Strategy 初始化失败可以通过 Management health 观察。
- Management 在调度器前启动、交易会话销毁后保持可用，只在进程 stop 时关闭。
- SAR 使用资源入口初始化外置配置，并注册 JVM shutdown hook。
- 10 个交易 action 精确签名、管理 8 个路由、日志脱敏及阻塞隔离均有测试覆盖。

## 验证

- Valiant `mvn -q test`：PASS
- Valiant `mvn -q -DskipTests install`：PASS
- SAR `mvn -q -Dmaven.compiler.proc=full -Dmaven.compiler.release=22 test`：PASS（本机 JDK 25，目标 release 22）
- correctness reviewer：PASS（无 P0/P1）
- quality reviewer：PASS（无 P0/P1）

## 非阻断建议

- 后续可将延迟清理从 common pool/临时协调线程收敛到专用生命周期 executor。
- 后续可为 10 个 action 增加逐方法端到端参数名测试。
- 后续可增加 Strategy 失败 `reason` 的精确断言。
- 健康刷新观察异常时当前保留最近一次 `marketDataStatus`，并通过 `reason` 暴露观察失败。
- 同幂等键的在途请求当前等待 owner 完成；后续可增加等待超时，避免异常 owner 长期占用 worker。
