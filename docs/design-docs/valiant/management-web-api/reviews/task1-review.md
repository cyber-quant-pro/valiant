# Task 1 Code Review

- 状态：PASS
- 审查维度：正确性、安全、并发、持久化、可维护性、性能与测试
- 审查方式：两个独立 reviewer 并行审查，修复后定向复审

## 已关闭问题

- 拒绝 `.`、`..`、目录穿越和符号链接路径。
- 损坏 JSON 可使用原始文件 SHA-256 作为 `If-Match` 进行修复。
- 已有配置权限收敛到目录 `0700`、文件 `0600`。
- JVM 条带锁与 OS 文件锁覆盖同路径多 Store/多进程写入。
- 保存使用候选配置不可变副本，校验和落盘保持同一状态。
- 历史查询仅校验返回窗口内的正文哈希，避免全量历史 I/O。
- rename 后目录 fsync 失败使用明确的 commit-uncertain 异常，不误报成功。
- `ConfigSnapshot.toString()` 不输出配置正文。
- 增加并发写、注入持久化失败、真实符号链接、非法 JSON 修复和权限测试。

## 验证

- `mvn -q -Dtest=ConfigStoreTest test`：PASS
- correctness reviewer：PASS（无 P0/P1）
- quality reviewer：PASS（无 P0/P1）
