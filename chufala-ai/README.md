# 出发啦内部规划与聊天服务

服务只面向 Java。支持单独选点、按节点规划、流式聊天、时间表、雨天局部调整和可选的景点资料查询。Java 提供候选、天气工具数据和上次已确认的状态，复核关键字段后保存检查点与历史。Python 不连接业务数据库或 Redis，不自行重试、接管或发布浏览器事件。

## 运行

在本目录使用 Python 3.12 和 uv。参考 [.env.example](.env.example) 在进程环境设置变量，默认不自动读文件。给 Java 和 Python 设置相同的不含空格的随机可见 ASCII 凭证 `AI_INTERNAL_TOKEN`。单独为 Python 配置 `DEEPSEEK_API_KEY` 和 `AI_SELECTION_MODEL=deepseek-flash`。仅允许这一规划模型，未配置时就绪检查失败。密钥仅从运行环境注入。

```sh
uv sync --frozen
uv run uvicorn chufala_ai.main:app --host 127.0.0.1 --port 8010 --no-access-log
```

也可在本目录执行 `docker build -t chufala-ai:m6 .`，运行时通过环境变量注入上述配置，只在内部网络开放 8010。跨主机使用受保护的服务网络和 TLS。勿开启 SDK 调试或请求正文日志。

新任务和新消息由 Java 独立分组。账号范围、比例与订单工具开关只配置在 Java，Python 无需用户清单。见 [M6 兼容顺序与保留窗口](../chufala-backend/M6.md)。回退期间仍需支持原有工作流、在途停止和工具结果回传。

- `GET /live` 检查进程。`GET /ready` 检查本地配置和客户端初始化，不消耗模型额度，不保证上游账号可用。
- `POST /internal/v1/plans/select-attractions` 使用 Bearer 服务凭证。参见 [OpenAPI](openapi-v1.json)、[请求](evaluations/v1/request.json) 和 [响应](evaluations/v1/response.json)。业务编号为字符串，日期为日历日，金额为整数分。缺价为 null，零价为 0。响应中的用量来自上游，未知为 null。
- `POST /internal/v1/plans/advance` 每次执行 [一个节点](src/chufala_ai/planning/workflow.py)。请求携带 `taskId`、`attempt`、`stepId`、`workflowVersion`、`schemaVersion=1`、绝对截止时间 `deadlineEpochMs`、行程条件和当前步骤所需的快照。响应包含同一身份、状态增量、下一步、展示阶段和模型用量。候选限 50 个景点、20 家酒店。新任务使用 `python-v2`，仅选点调用模型，排序、时间校验、住宿和费用使用确定性规则。保留 `python-v1` 供在途任务恢复。
- `POST /internal/v1/plans/propose` 使用相同的服务凭证，根据第二天快照、锁定项、候选、行程编号和基础版本计算雨天替换顺序。只返回编号或无法调整的原因。Java 根据业务快照重建差异，独立处理确认、拒绝与撤销。详见[验收与回退](../chufala-backend/M4.md)。
- `POST /internal/v1/plans/stop` 使用相同的 Bearer 凭证，正文为 `{"taskId":"example","attempt":1}`。同批次并行请求或已停止的执行返回 409。停止信号保留 310 秒。当前以单进程运行，勿启用多个 Uvicorn worker 或在多个进程间随机分配同一批次的请求。停止在途调用属于尽力操作，Java 独立拒绝迟到结果。两端时钟需同步。
- 规划内部认证失败返回 401，输入错误 422，配置缺失 503，模型拒绝或输出不合法 502，超时 504。模型只请求一次，总期限 55 秒。上游响应的模型标识必须与获准的 `deepseek-flash` 完全一致。可选提示按位置补空字符串。禁止把模型输出直接当作正式行程。

## 聊天流

Java 配置 `AI_CHAT_ENGINE=python` 后，沿用 `AI_INTERNAL_URL` 和 `AI_INTERNAL_TOKEN`。Python 聊天与规划独立，`/ready` 只检查规划配置。聊天按 Java 允许的模型调用 OpenAI 兼容流，HTTPX 不读取系统代理，缺少必需密钥时返回 503。请勿把内部端口代理到浏览器。

| Java 选择 | Python 进程配置 |
| --- | --- |
| qwen | 默认使用本机 Ollama 的 qwen3:0.6b，`AI_QWEN_CHAT_URL` 为兼容接口完整 URL |
| deepseek | Java 校验会员资格，Python 使用上述 DeepSeek 配置 |
| doubao | 仅用于当前轮的已授权 HTTPS 图片，配置 `DOUBAO_API_KEY`，模型为 doubao-seed-1-6-flash-250828 |

三个内部 POST 路径均要求 Bearer 服务凭证和本次执行身份。保持单进程运行，或确保同一执行的全部请求到达同一进程。执行身份包含字符串 `messageId`、批次 `attempt` 和 Java 生成的随机短期凭证 `grant`。凭证不进入模型上下文。

- `/internal/v1/chat/stream` 按行发送 NDJSON。每行带执行身份、从 1 递增的 `sequence`、`type` 及 `payload`。类型限 delta、toolCall、complete、failed。收到 toolCall 后由调用方 Java 执行受限回调。模型不能发布报价卡。
- `/internal/v1/chat/result` 按同一身份和 `toolCallId` 交还一次工具结果。已停止、重复或无等待者返回 409。工具结构化金额以分计。旧行程摘要中的元有显式单位。
- `/internal/v1/chat/stop` 通知停止在途处理，已关闭的执行标记保留 310 秒。上游接收后的请求可能仍会产生费用。流中断时以 Java 的生成状态为准，Python 不重做模型或工具请求。

## 可选的景点资料

仅用于 Python 文字聊天。默认 `AI_KNOWLEDGE_URL` 为空，不加载资料、不访问向量库。需要时配置 Milvus HTTP 根地址、`AI_KNOWLEDGE_CATALOG`（本机审核过的 UTF-8 JSON 数组路径）与可选的 `AI_KNOWLEDGE_TOKEN`。导入进程用写权限执行 `uv run python -m chufala_ai.knowledge.index`，服务进程用只读权限加载同一份清单，重启后生效。不要把令牌写进地址或提交资料副本。清空地址并重启即可关闭，不改变规划、模型就绪检查或 Java 实验接口。

- 格式见[合成样例](evaluations/v1/knowledge.json)，仅供隔离复验。资料由维护者核对出处、城市、景点、主题、更新日和有效期后导入，编号唯一。只写入 `chufala_travel_guide_v1`，按编号更新，不删除历史行。撤下资料时从审核清单移除并重启，旧索引中未匹配本机版本的内容不会展示。
- 问法示例为“查资料 杭州云舟馆建筑特色”。提供城市和景点全名，主题限历史沿革、建筑特色、参观礼仪和无障碍设施。用本地字符二元组向量检索前 20 条，按主题、地点、有效期和新版优先筛选，引用原文和出处。日期按东八区，含首尾。同日冲突、无可靠命中或查询超时均说明限制。实时查询走业务工具。
- `tests/replay.py --chat` 默认以合成索引回放。指定 `CHUFALA_TEST_MILVUS_PORT` 时只对已导入上述样例的回环实例检索。设 `CHUFALA_TEST_KNOWLEDGE_OFF=1` 可复验关闭后的规划与聊天。

## 离线验证

保留同一仓库的 [M0 合成数据](../chufala-backend/chufala-web/src/test/resources/m0/)。测试使用 HTTPX 模拟模型提供方，执行实际 SDK 和结构化校验，不需真实凭据。变更协议后执行 `uv run python -m chufala_ai.api.export` 并核对变更。

```sh
uv sync --frozen
uv run ruff check .
uv run pyright
uv run pytest
```

使用 JDK 21 和 Maven 执行 `uv run python tests/replay.py` 做 [杭州七组跨语言回放](../chufala-backend/M1.md)。如已缓存 Maven 依赖，追加 `-o`。脚本只在本机临时端口启动 FastAPI，随后执行 Java 规划入口测试，结束时关闭服务。模拟模型只存在于测试脚本中，不接受业务请求切换模拟场景。

按 [隔离测试说明](../chufala-backend/REGRESSION.md#复现) 配置专用本机 MySQL 与 Redis 后，执行 `uv run python tests/replay.py --workflow` 运行 M2 故障回放。只用可清空的专用实例，测试会扫描活动任务并在随机测试库内建表，结束后移除该库。执行 `uv run python tests/replay.py --chat` 做 [M3 聊天回放](../chufala-backend/M3.md)，同样需要隔离实例。各项回放均可加 `-o` 让 Maven 离线运行。
