# 出发啦内部规划与聊天服务

服务只面向 Java。支持按节点规划、流式聊天、时间表、雨天局部调整和可选的景点资料查询。Java 提供候选、天气工具数据和上次已确认的状态，复核关键字段后保存检查点与历史。和风天气认证只配置在 [Java 后端](../README.md#和风天气)。新请求的 `state.weatherSource` 为和风天气，旧版请求省略该字段时沿用高德地图 MCP 标记。`daytemp` 和 `nighttemp` 在和风天气预报中分别传入当日最高温和最低温。Python 不连接业务数据库或 Redis，不自行重试、接管或发布浏览器事件。

## 运行

在本目录使用 Python 3.12 和 uv。参考 [.env.example](.env.example) 在进程环境设置变量，默认不自动读文件。给 Java 和 Python 设置相同的不含空格的随机可见 ASCII 凭证 `AI_INTERNAL_TOKEN`。单独为 Python 配置 `DEEPSEEK_API_KEY` 和 `AI_SELECTION_MODEL=deepseek-flash`。仅允许这一规划模型，未配置时就绪检查失败。密钥仅从运行环境注入。

```sh
uv sync --frozen
uv run uvicorn chufala_ai.main:app --host 127.0.0.1 --port 8010 --no-access-log
```

也可在本目录执行 `docker build -t chufala-ai:m7 .`，运行时通过环境变量注入上述配置，只在内部网络开放 8010。跨主机使用受保护的服务网络和 TLS。勿开启 SDK 调试或请求正文日志。

Java 负责权限和订单工具开关。新请求统一进入 Python。仅 M6 兼容组合接手旧执行，见 [M7 版本与保留窗口](../chufala-backend/M7.md)。

- `GET /live` 检查进程。`GET /ready` 检查本地配置和客户端初始化，不消耗模型额度，不保证上游账号可用。
- 内部请求使用 Bearer 服务凭证，见 [OpenAPI](openapi-v1.json)。业务编号为字符串，日期为日历日，金额为整数分。缺价为 null，零价为 0。用量未知为 null。
- `POST /internal/v1/plans/advance` 每次执行 [一个节点](src/chufala_ai/planning/workflow.py)。请求携带 `taskId`、`attempt`、`stepId`、`workflowVersion`、`schemaVersion=1`、绝对截止时间 `deadlineEpochMs`、行程条件和当前步骤所需的快照。响应包含同一身份、状态增量、下一步、展示阶段和模型用量。候选限 50 个景点、20 家酒店。新任务使用 `python-v2`，仅选点调用模型，排序、时间校验、住宿和费用使用确定性规则。工作流版本须为 `python-v2`，旧版本请求返回 422。
- `POST /internal/v1/plans/propose` 使用相同的服务凭证，根据指定日快照、锁定项、候选、行程编号和基础版本计算上午避雨替换顺序。日期序号为 1 至 14，Java 另行核对实际天数。只返回编号或无法调整的原因。Java 根据业务快照重建差异，独立处理确认、拒绝与撤销。旧 Python 仅接受第二天，升级时先更新 Python。详见[原版验收与回退](../chufala-backend/M4.md)。
- `POST /internal/v1/plans/stop` 使用相同的 Bearer 凭证，正文为 `{"taskId":"example","attempt":1}`。同批次并行请求或已停止的执行返回 409。停止信号保留 310 秒。停止在途调用属于尽力操作，Java 独立拒绝迟到结果。两端时钟需同步。
- 规划内部认证失败返回 401，输入错误 422，配置缺失 503，模型拒绝或输出不合法 502，超时 504。模型只请求一次，总期限 55 秒。上游响应的模型标识必须与获准的 `deepseek-flash` 完全一致。可选提示按位置补空字符串。禁止把模型输出直接当作正式行程。

## 多进程配置

默认使用单地址、单 worker，Java 留空 `AI_INTERNAL_ENDPOINTS`，Python 使用 `AI_REQUIRE_OWNER=false`。启用多个 Python 进程时，每个地址仍限一个独立 worker。以下配置示例在同一台机器分别监听 8011 和 8012。

| 进程 | 环境变量 |
| --- | --- |
| 每个 Java 实例 | `AI_INTERNAL_ENDPOINTS=a=http://127.0.0.1:8011,b=http://127.0.0.1:8012` |
| 池内每个 Python 实例 | `AI_REQUIRE_OWNER=true` |

使用相同的 `AI_INTERNAL_TOKEN`。每个别名对应可信的 HTTP(S) 根地址，不含路径、尾斜杠、查询或凭证。不同 Java 进程使用一致的别名和地址。禁止在单个地址后随机转发到不同进程。

Java 在新批次通过带鉴权的 `GET /internal/v1/capabilities` 核对协议、能力、强制绑定和启动标识。能力来自本机配置，上游能否完成请求仍需实测。业务请求带 `X-AI-Owner`，进程重启、错投或强制模式缺少标识时返回 409 `wrong_owner`。聊天流、工具结果和停止共用一条绑定。规划按任务与批次在 Redis 保存绑定，跨 Java 实例取消时复用。停止回执中的 `signalled` 表示已发出取消，`registered` 表示登记了停止，聊天 `closed` 表示此前已结束。

切换时先准备独立地址，验证新实例，再把新批次分配给它们。等在途批次结束后再下线旧进程。回退也需排空绑定，再恢复单地址与默认配置。保留业务数据与 Redis 状态。

## 聊天流

Java 使用 `AI_INTERNAL_URL` 和 `AI_INTERNAL_TOKEN`。Python 聊天与规划独立，`/ready` 只检查规划配置。聊天按 Java 允许的模型调用 OpenAI 兼容流，HTTPX 不读取系统代理，缺少必需密钥时返回 503。请勿把内部端口代理到浏览器。

| Java 选择 | Python 进程配置 |
| --- | --- |
| qwen | 默认使用本机 Ollama 的 qwen3:0.6b，`AI_QWEN_CHAT_URL` 为兼容接口完整 URL |
| deepseek | Java 校验会员资格，Python 使用上述 DeepSeek 配置 |
| doubao | 仅用于当前轮的已授权 HTTPS 图片，配置 `DOUBAO_API_KEY`，模型为 doubao-seed-1-6-flash-250828 |

三个内部 POST 路径均要求 Bearer 服务凭证和本次执行身份。保持单进程运行，或确保同一执行的全部请求到达同一进程。执行身份包含字符串 `messageId`、批次 `attempt` 和 Java 生成的随机短期凭证 `grant`。凭证不进入模型上下文。

- `/internal/v1/chat/stream` 按行发送 NDJSON。每行带执行身份、从 1 递增的 `sequence`、`type` 及 `payload`。默认类型为 delta、toolCall、complete、failed。收到 toolCall 后由调用方 Java 执行受限回调。模型不能发布报价卡。
- Java 可在此请求中带 `X-Chat-Progress: 1`。只有真正开始资料检索才会返回 `knowledge`，依次发送 `running` 和 `done`、`empty`、`unavailable` 三者之一。检索关闭、跳过或未匹配到唯一景点时不发。旧 Java 不传此头，旧 Python 会忽略此头。
- 同时带 `X-Chat-Details: 1` 时，检索命中会把结束载荷从字符串 `done` 扩展为对象，包含 `status=done`、`attraction`、`topic` 和 `source`。信息来自经过校验的知识库条目，只展示正文实际引用的资料。未命中、不可用和旧客户端仍使用原有字符串。这里未调用互联网搜索服务。
- Java 另传 `X-Chat-Thinking: 1` 时，模型在正文或工具调用前返回非空的独立思考片段才会触发 `thinking`。每轮发送的 `topics` 按关键词出现顺序列出最多三个旅行主题，可能为空。开始时 `elapsedMs` 为 null，出现新主题时更新快照，首段正文或工具调用到达时给出这一轮的毫秒数。主题仅表示提及，不能用来确认天气、价格或订单状态。无此请求头时保持原有事件集。
- 同时传入 `X-Chat-Summary: 1` 时，符合条件的思考轮次会向同一模型额外请求一次公开摘要，DeepSeek 的摘要请求关闭深度思考。输入限本轮问题、上一段公开摘要和允许展示的查询类别。成功核对时间后只补充“上午”“夜间”等时段。摘要请求不含历史、行程快照、工具参数、原始结果或思考原文。
- 可选的 `thinking.payload.summary` 是截至当前的完整文本，最多 150 个字符，后续快照只追加内容。客户端按同一轮覆盖展示。每次摘要请求最多生成 200 个 token，可能增加费用和延迟，单次等候最多 6 秒，计入该轮耗时。图片、订单等敏感问题及过短问题会跳过。超时、过滤或失败时保留已发送的部分和主题，继续生成正文。
- 同一次回答调用工具后，Python 按 [DeepSeek 思考模式说明](https://api-docs.deepseek.com/guides/thinking_mode/)向原模型回传本轮的 `reasoning_content`。原文只用于本次工具续答，不进入 Java 事件、聊天记录或日志。
- `/internal/v1/chat/result` 按同一身份和 `toolCallId` 交还一次工具结果。已停止、重复或无等待者返回 409。工具结构化金额以分计。旧行程摘要中的元有显式单位。
- `/internal/v1/chat/stop` 通知停止在途处理，已关闭的执行标记保留 310 秒。上游接收后的请求可能仍会产生费用。流中断时以 Java 的生成状态为准，Python 不重做模型或工具请求。

## 可选的景点资料

仅用于 Python 文字聊天。默认 `AI_KNOWLEDGE_URL` 为空，不加载资料、不访问向量库。需要时配置 Milvus HTTP 根地址、`AI_KNOWLEDGE_CATALOG`（本机审核过的 UTF-8 JSON 数组路径）与可选的 `AI_KNOWLEDGE_TOKEN`。导入进程用写权限执行 `uv run python -m chufala_ai.knowledge.index`，服务进程用只读权限加载同一份清单，重启后生效。不要把令牌写进地址或提交资料副本。清空地址并重启即可关闭，不改变规划、模型就绪检查或 Java 实验接口。

- 在配置地址后可执行 `uv run --frozen python -m chufala_ai.knowledge.check`。它只调用 Milvus v2 的 `collections/has` 检查目标集合，不需要审核清单，也不会导入资料。集合存在仍需用审核过的样本核对来源和版本。
- 格式见[合成样例](evaluations/v1/knowledge.json)，仅供隔离复验。资料由维护者核对出处、城市、景点、主题、更新日和有效期后导入，编号唯一。只写入 `chufala_travel_guide_v1`，按编号更新，不删除历史行。撤下资料时从审核清单移除并重启，旧索引中未匹配本机版本的内容不会展示。
- 问法示例为“查资料 杭州云舟馆建筑特色”。提供城市和景点全名，主题限历史沿革、建筑特色、参观礼仪和无障碍设施。用本地字符二元组向量检索前 20 条，按主题、地点、有效期和新版优先筛选，引用原文和出处。日期按东八区，含首尾。同日冲突、无可靠命中或查询超时均说明限制。实时查询走业务工具。
- `tests/replay.py --chat` 默认以合成索引回放。指定 `CHUFALA_TEST_MILVUS_PORT` 时只对已导入上述样例的回环实例检索。设 `CHUFALA_TEST_KNOWLEDGE_OFF=1` 可复验关闭后的规划与聊天。

### 使用审核清单复验真实检索

在本目录使用环境变量，或在本地 `.env` 配置正式集合地址、清单路径及必要的只读令牌。项目忽略 `.local/knowledge/` 下的审核清单和核验记录。运行服务时需显式加载相同的清单，例如 `uv run --env-file .env uvicorn chufala_ai.main:app --host 127.0.0.1 --port 8010 --no-access-log`。容器部署须把清单挂载到对应路径。

以下检查使用现有索引，只对 Milvus 发出读取请求。切勿向已有正式集合导入合成样例。

```sh
uv run --frozen --env-file .env python -m chufala_ai.knowledge.check
uv run --frozen --env-file .env python tests/verify_knowledge.py
```

[检索验证](tests/verify_knowledge.py)根据北京时间选择清单中的当前版本，分别用规范问法和主题别名检查前 20 名、最终引用及耗时，同时验证缺少地点、实时问题和过期降级。任一有效条目未能正确引用即失败。只允许目标集合的向量搜索，不调用模型。

还可在[独占 MySQL 和 Redis](../chufala-backend/REGRESSION.md#复现)上运行 `uv run --frozen --env-file .env python tests/replay.py --knowledge`。Java 使用临时测试账号，从对话入口核对引用、落库、历史排除和 SSE 续传。测试会在临时目录生成所需的预期答复，结束后自动清理。该命令不对线上业务库执行。

## 可选预算图（P4 至 P5b 隔离验证）

默认 `AI_BUDGET_GRAPH_ENABLED=false`，`AI_BUDGET_GRAPH_DSN` 留空。应用不注册 `/internal/v2`，启动、普通规划和聊天不连接 PostgreSQL。Java 继续使用 `python-v2`。浏览器没有预算试点入口。

正式依赖已锁定在主项目。只验证合成数据时，在本目录使用普通非 root 账号运行以下命令。回放自建专用临时 PostgreSQL，启动独立 Uvicorn 进程，使用模拟模型，不读取业务库地址。Windows 的临时数据库在回环端口使用信任认证，请在独占测试机执行。PowerShell 环境设置见 [P4 验收](../LANGGRAPH_P4_ACCEPTANCE.md)。

```sh
uv run --frozen --group graph-test python -m pytest tests/budget_http.py -q
uv run --frozen --group graph-test python -m pytest tests/budget_java_http.py -q
```

第二条是 [P5a 跨端契约回放](../LANGGRAPH_P5A_ACCEPTANCE.md)，还需 JDK 21、Maven 和已缓存的后端测试依赖。它通过测试类发送 Java 报文，进程退出后查回新中断。内部图修订号为 `budget-pilot-2`。等待期间价格依据改变时，原交互失效，达标也必须重新确认。旧修订不能直接恢复到新图，保留原制品和已写凭据供核对。

[P5b 业务回放](../LANGGRAPH_P5B_ACCEPTANCE.md)使用 `uv run --frozen --group graph-test python tests/budget_replay.py --workflow`。除上述环境外，必须先准备[独占回环 MySQL 和 Redis](../chufala-backend/REGRESSION.md#复现)，显式设置 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。回放会建删随机库，自建临时 PostgreSQL，以合成登录凭据经 Spring MVC 和事务代理执行。不要接入任何日常开发库或共享实例。

[P7 双实例回放](../LANGGRAPH_P7_ACCEPTANCE.md)用 `uv run --frozen --group graph-test python tests/budget_replay.py --dual --browser`。先准备[独占空实例、前端构建和旧制品依赖](../chufala-backend/REGRESSION.md#p7-双实例故障回放)。脚本只向自建进程传临时连接串，不读取业务配置。两个图进程共享一个临时 PostgreSQL，每个 Java 实例的 `ai.internal.url` 分别接到一个固定上游代理。回放会终止自建进程、停用临时库的新连接、在隔离样例移除并还原检查点、备份和恢复副本。测试退出时清理自建进程和随机库，独占 Redis 与 MySQL 实例由启动者销毁。缺任一条件应停止。

如需手动检查内部服务，先给初始化进程单独注入新建、空的专用 PostgreSQL 连接串 `AI_BUDGET_GRAPH_DSN`，运行 `uv run --frozen python -m chufala_ai.budget.store`。此命令创建 saver 表和预算凭据，可重复运行。应用启动与请求不会自动建表。运行账号需对专库中的这些表有读写权限。使用直连或保持会话的连接，事务级连接池无法保证锁与写入同属一条后端会话。

仅在内部测试进程显式设置 `AI_BUDGET_GRAPH_ENABLED=true` 和专库连接串，每个地址一个 worker。Windows 使用 `uv run --frozen uvicorn chufala_ai.main:app --loop asyncio:SelectorEventLoop --host 127.0.0.1 --port 8010 --no-access-log`。带内部 Bearer 访问 `GET /internal/v2/capabilities`，核对版本、`boot` 和 `storageReady`。五个 POST 都要另带该进程的 `X-AI-Owner`。缺专库时图不可用，`/ready` 仍只检查原规划配置。关闭开关并重启可撤回内部路由，保留已写凭据供核对。不要向浏览器转发内部协议。

## 离线验证

保留同一仓库的 [M0 合成数据](../chufala-backend/chufala-web/src/test/resources/m0/)和[预算契约样例](../chufala-backend/chufala-web/src/test/resources/budget/contract/)。测试使用 HTTPX 模拟模型提供方，执行实际 SDK 和结构化校验，不需真实凭据。

`uv run --frozen python -m chufala_ai.api.export --check` 只读核对三份 OpenAPI，变更契约后去掉 `--check` 重新导出。[现有 v1](openapi-v1.json) 对应默认 FastAPI 应用。[预算图内部协议](openapi-v2.json)单独导出，需显式启用。[浏览器协议](openapi-interactive.json)包含 P5b 的 Java 接口及 [P6 的 SSE 契约](../LANGGRAPH_P6_ACCEPTANCE.md)。Java 序列化回读步骤见 [P2 验收](../LANGGRAPH_P2_ACCEPTANCE.md)。

```sh
uv sync --frozen
uv run ruff check .
uv run pyright
uv run pytest
```

使用 JDK 21 和 Maven。杭州选点样例现通过完整工作流入口验证。模拟模型只存在于测试脚本中。

按 [隔离测试说明](../chufala-backend/REGRESSION.md#复现) 配置专用本机 MySQL 与 Redis 后，执行 `uv run python tests/replay.py --workflow` 运行规划故障回放。只用可清空的专用实例，测试会扫描活动任务并在随机测试库内建表，结束后移除该库。执行 `uv run python tests/replay.py --chat` 做 [聊天与工具回放](../chufala-backend/M7.md)，同样需要隔离实例。各项回放均可加 `-o` 让 Maven 离线运行。

真实聊天验收需同样的隔离服务，并在进程环境设置 `DEEPSEEK_API_KEY`。显式执行 `uv run python tests/replay.py --deepseek` 会向 DeepSeek 官方服务提出一条苏州一日游问题，验证思考摘要、景点和天气查询。景点和天气使用隔离样例，不代表实时预报。此模式最多发送六次付费模型请求，即使 Maven 离线也需要联网。公开聊天事件及相对时间保存在 `chufala-backend/chufala-web/target/deepseek-preview.json`。普通 `--chat` 仅使用模拟模型。
