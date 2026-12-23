# 后端开发

以下路径和命令相对于 `chufala-backend/`。共享类型与工具放在 `chufala-common`，业务入口在 `chufala-web/src/main/java/com/hope/chufala/`。涉及存储时同时检查 Mapper 和对应的 XML。

## 按业务选择回归场景

- 行程和聊天参考 [REGRESSION.md](REGRESSION.md)。修改 `agent/`、`infra/task/` 或 `infra/stream/` 时，检查用户归属、断线后按 `Last-Event-ID` 重放和显式取消。断线本身不取消任务。
- 改模型、提示词或工具时，用相同输入对照修改前后的结果，覆盖正常输出、缺失字段和约束冲突。区分模拟测试与真实模型评测。
- 预订重试沿用同一签名报价与请求编号，重复请求只能生成一笔订单。逐晚扣减 `room_daily_stock`，任一晚不足时整笔回滚。助手只能生成草稿，下单需用户明确确认。
- 支付状态以服务端验签和业务校验为准。覆盖重复通知和取消竞态，渠道状态不明时保留库存。
- 变更表结构时同步 `db/chufala_db.sql`、`db/migration/` 增量脚本和升级说明。完整脚本会删表，只用于新建空库。

## 验证

用 JDK 21 对齐 [CI](../.github/workflows/backend.yml)，保持 POM 的 Java 17 编译目标。在本目录运行 `mvn -B --no-transfer-progress test`。

默认排除 `external` 测试。MySQL 预订和 Redis 恢复测试只连接隔离实例，按 [复现说明](REGRESSION.md#复现) 设置 `CHUFALA_TEST_*`。未配置端口时两项会跳过，报告时单独列出。
