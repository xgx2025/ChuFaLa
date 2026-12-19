# 出发啦内部规划服务

服务只面向 Java。支持 M1 单独选点与 M2 按节点推进。Java 提供候选、天气工具数据和上次已确认的状态，复核关键字段后保存检查点与历史。Python 不连接业务数据库或 Redis，不自行重试、接管或发布浏览器事件。

## 运行

在本目录使用 Python 3.12 和 uv。参考 [.env.example](.env.example) 在进程环境设置变量，默认不自动读文件。给 Java 和 Python 设置相同的不含空格的随机可见 ASCII 凭证 `AI_INTERNAL_TOKEN`。单独为 Python 配置 `DEEPSEEK_API_KEY` 和 `AI_SELECTION_MODEL=deepseek-flash`。仅允许这一规划模型，未配置时就绪检查失败。密钥仅从运行环境注入。

```sh
uv sync --frozen
uv run uvicorn chufala_ai.main:app --host 127.0.0.1 --port 8010 --no-access-log
```

也可在本目录执行 `docker build -t chufala-ai:m2 .`，运行时通过环境变量注入上述配置，只在内部网络开放 8010。跨主机使用受保护的服务网络和 TLS。勿开启 SDK 调试或请求正文日志。

- `GET /live` 检查进程。`GET /ready` 检查本地配置和客户端初始化，不消耗模型额度，不保证上游账号可用。
- `POST /internal/v1/plans/select-attractions` 使用 Bearer 服务凭证。参见 [OpenAPI](openapi-v1.json)、[请求](evaluations/v1/request.json) 和 [响应](evaluations/v1/response.json)。业务编号为字符串，日期为日历日，金额为整数分。缺价为 null，零价为 0。响应中的用量来自上游，未知为 null。
- `POST /internal/v1/plans/advance` 每次执行 [一个节点](src/chufala_ai/planning/workflow.py)。请求携带 `taskId`、`attempt`、`stepId`、`workflowVersion=python-v1`、`schemaVersion=1`、绝对截止时间 `deadlineEpochMs`、行程条件和当前步骤所需的快照。响应包含同一身份、状态增量、下一步、展示阶段和模型用量。候选限 50 个景点、20 家酒店。住宿和预算复用同一批报价快照。
- `POST /internal/v1/plans/stop` 使用相同的 Bearer 凭证，正文为 `{"taskId":"example","attempt":1}`。同批次并行请求或已停止的执行返回 409。停止信号保留 310 秒。当前以单进程运行，勿启用多个 Uvicorn worker 或在多个进程间随机分配同一批次的请求。停止在途调用属于尽力操作，Java 独立拒绝迟到结果。两端时钟需同步。
- 内部认证失败返回 401，输入错误 422，配置缺失 503，模型拒绝或输出不合法 502，超时 504。模型只请求一次，总期限 55 秒。上游响应的模型标识必须与获准的 `deepseek-flash` 完全一致。可选提示按位置补空字符串。禁止把模型输出直接当作正式行程。

## 离线验证

保留同一仓库的 [M0 合成数据](../chufala-backend/chufala-web/src/test/resources/m0/)。测试使用 HTTPX 模拟模型提供方，执行实际 SDK 和结构化校验，不需真实凭据。变更协议后执行 `uv run python -m chufala_ai.api.export` 并核对变更。

```sh
uv sync --frozen
uv run ruff check .
uv run pyright
uv run pytest
```

使用 JDK 21 和 Maven 执行 `uv run python tests/replay.py` 做 [杭州七组跨语言回放](../chufala-backend/M1.md)。如已缓存 Maven 依赖，追加 `-o`。脚本只在本机临时端口启动 FastAPI，随后执行 Java 规划入口测试，结束时关闭服务。模拟模型只存在于测试脚本中，不接受业务请求切换模拟场景。

按 [隔离测试说明](../chufala-backend/REGRESSION.md#复现) 配置专用本机 MySQL 与 Redis 后，执行 `uv run python tests/replay.py --workflow` 运行 M2 故障回放。只用可清空的专用实例，测试会扫描活动任务并在随机测试库内建表，结束后移除该库。两种回放均可加 `-o` 让 Maven 离线运行。
