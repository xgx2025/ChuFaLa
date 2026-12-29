# Java 后端接口与回归测试

## 数据库升级

新建空库使用 [完整结构](db/chufala_db.sql)。已有库请先备份，确认已具备逐日库存和 [支付状态枚举](db/migration/20261022_pay_record_status_enum.sql)，核对变更记录、字段和唯一索引后，只按顺序补缺少的增量，每份只执行一次。存在部分升级时先停止并核对，禁止盲目重跑。迁移基线 `9d26361` 的完整结构已经包含第 1 至 3 步，普通 M7 路径只需第 4 至 6 步。完成 M5 的普通库无需追加 SQL。第 7 步仅供交互预算隔离试点。

1. [行程与聊天](db/migration/20261219_agent.sql) 增加任务唯一键和消息生成状态。旧历史允许空任务编号，旧消息按已完成处理，无法追溯旧的中断状态。
2. [预订请求](db/migration/20261219_booking.sql) 增加按用户、请求编号唯一的预订记录。升级前的旧签名报价需重新获取。
3. [退款记录](db/migration/20261219_refund.sql) 增加认领次数、下次核对时间和处理日志。
4. [聊天报价关联](db/migration/20261220_chat.sql) 为 `hotel_booking_request` 增加可空的消息编号、工具调用编号、公开摘要和联合唯一键。已有库在启用聊天报价前需完成这项升级。早期无消息关联的草稿仍可按原编号确认，无法从历史反推卡片。
5. [行程提案与版本](db/migration/20261220_trip.sql) 新建 `plan_proposal` 和 `plan_version`。保留原表、任务唯一键和所有订单。行程读写依赖这两张表，必须在服务读取历史前完成升级。无需回填首版。
6. [长期偏好](db/migration/20261220_preference.sql) 新建 `travel_preference`。不从历史、账号资料或对话填充。启用偏好管理前执行，保留原表和既有数据。
7. [交互预算 P3](db/migration/20261226_plan_run.sql) 只新增七张 InnoDB 表，依赖 MySQL 8。先确认无同名表，执行一次，核对生成列、中文注释和唯一索引。旧历史与 Redis 任务不迁移。模板 `ai.budget.admission-enabled` 默认关闭，所有 Java 实例和表结构都就绪后才可在隔离环境统一开启。此项同时启用两种任务共用的创建准入、试点路由和独立扫描。默认不放行交互式新建。普通任务仍由 Redis NX 取得占用。遇到未确认的预留，暂停该用户新建并查明原进程和 Redis 结果，不按时间清除。回退先停交互新建，核对[只读统计](db/inspection/plan_run.sql)及 Redis 占用，排空在途和未决预留后才统一撤守卫，保留表。

升级时先等旧版规划任务结束。新版使用单实例 Redis 的 Lua 脚本和活动任务索引，检查点依赖 Redis 数据保留。启动所需基础设施和配置模板见 [项目说明](../README.md)。按 [M7 演练](M7.md) 验证旧库升级、兼容包回读及原游标补发。兼容版本切换无需清理历史、聊天记忆、报价或 Redis。

## 行程与聊天

登录后向 `POST /agent/plan` 发送以下 JSON。请求路径相对于后端 API 根路径。

```json
{
  "destination": "杭州",
  "people": 2,
  "startDate": "2030-04-01",
  "dayNum": 3,
  "preferences": ["历史文化", "自然风光"],
  "budget": 2000,
  "roomCount": 1,
  "checkIn": "2030-04-01",
  "checkOut": "2030-04-03"
}
```

- 支持 1 至 14 天、1 至 30 人。房间数默认 1，日期默认首日入住、末日退房，同日入住退房按零晚计。住宿取每晚首选酒店的估价。超预算时最多进行一轮低价住宿替换，保留景点。结果中的 `budgetSummary.total` 是已知费用小计，缺价项目在 `missing`，超额在 `overBudget`。Java 复核完整时段与费用。Python 规划支持[时间约束、局部调整和版本确认](M4.md)。
- 行程详情和按任务查询都返回本人最新版，旧行程视为第 1 版。已结束的规划 SSE 仍重放当时的结果。聊天中的 `tripProposal` 只供比较，历史消息可通过 `proposal` 恢复。确认、拒绝和撤销分别使用 `POST /agent/plan/{planId}/proposals/{proposalId}/{confirm|reject|undo}`，正文如 `{"confirmed":true,"baseVersion":1}`。撤销传被撤销的已确认版本号。冲突返回 HTTP 409，应重新读取行程后比较。
- `GET /agent/plan/{id}/weather` 按本人行程的目的地和日期查询[和风天气](../README.md#和风天气)。只返回有完整预报的日期，字段包含 `day`、`weatherDate`、`weather`、`temperature`、`weatherSource`、`weatherQueriedAt` 和可选的 `weatherAttributions`。无匹配预报时 `data` 为空数组。其他账号或不存在的行程返回 404。读取不修改版本或数据库。离线测试见 `QWeatherClientTest` 和 `AgentProgressReplayTest`。
- `GET /agent/progress/{taskId}` 支持续传。每个用户同时可运行一个规划和一个聊天。规划按节点保存检查点，进程失联后最多接管两次，单节点等待 75 秒，任务超时由定时扫描处理。已写入历史时按任务编号取回结果。中断节点尚未保存时，恢复可能再次调用模型。
- `complete` 和 `GET /agent/plan/{id}` 的结果均含字符串 `planId`。旧行程使用历史表主键。进度过期或旧事件缺少 ID 时用 `GET /agent/plan/task/{taskId}` 找回本人的提交结果，任务仍存在但尚未写入时 `data` 为空，无归属或找不到任务及历史时返回 404。
- `DELETE /agent/plan/{taskId}` 保存前取消成功时返回空数据，SSE 沿用 `failed` 并标明已取消。已开始保存时返回 `data: "SAVING"`，已结束时返回任务状态。此时应保留订阅并按原编号查询结果。断开连接本身不取消任务。
- `DELETE /agent/chat/stream/{messageId}` 取消聊天。`complete`、`failed`、`cancelled` 是终态，保留已收到的部分文字。历史消息的 `generationStatus` 为 `GENERATING`、`COMPLETED`、`FAILED` 或 `CANCELLED`。参见[杭州样例与浏览器复现步骤](M0.md)。
- 聊天可选 SSE 事件 `progress` 与正文共用 `Last-Event-ID`。解码外层字符串后得到 `{conversationId, messageId, steps}`，编号均为字符串。每条助手消息对应一次运行，按顺序覆盖完整步骤列表。步骤包含 `kind`、`state`，状态为 `RUNNING`、`DONE`、`EMPTY` 或 `UNAVAILABLE`，结束时可带 `elapsedMs`。回复终态仍由原事件或本人历史决定。历史的可选 `progress` 随 Redis 流保留两小时，过期不影响正文、报价和提案。先后升级 Java 与 Python 均可，无需改表。
- 旅行顾问和浮窗在“处理过程”下按发生顺序平级显示思考与工具步骤，完成后标题为“已处理”。`THINKING` 步骤另带 `topics`（最多三个主题，允许为空）及可选的纯文本 `summary`。同一轮摘要最多 150 个字符，后续快照只能追加。工具调用前后分轮记录，思考时间含生成公开摘要的时间。
- 工具成功时可带 `detail`，包含可选的查询主题字符串 `subject` 和纯文本标签数组 `items`（最多 50 项，每项不超过 80 个字符）。只展示通过校验的名称、房型或查询时余量、逐日预报、时间、调整建议中的景点和命中资料的出处。订单、报价、昵称不附带结果。行程建议不改变已保存的计划，确认操作仍在独立卡片上完成。完整规划进度继续使用 `/agent/progress/{taskId}`。
- 回看时展开某次思考并收起一条查询，其他步骤保持当前状态。超过四个标签时可用“+N”展开其余结果。旧版没有详情的记录仍可展示。连续的旧同类记录保留次数，新记录可分别展开。
- 生成时新一轮自动展开，手动收起后续传不应重新展开。正文无需等动画结束。短回复在最后一段摘要到达后留出约 1.8 秒再折叠，手动操作优先。回看时分别展开两轮、再收起其中一轮，另一轮应保持展开。重新加载后从本人的有效历史恢复内容，不恢复手动开合状态。摘要不进入后续提问的正文上下文。
- 本地构建前端后，在前端目录用装有 Playwright 的 Python 执行 `python tests/chat_progress_browser.py`。测试仅访问本机静态页面和合成 API，使用无头 Chrome 检查旅行顾问及浮窗。可通过 `GUIDE_DIST` 指定构建目录。手动验证可在旅行顾问选择 DeepSeek，询问“明天去西湖步行，要带伞吗？”并核对思考摘要和实际天气查询的顺序。思考步骤不显示主题标签，只有查询结果显示标签。没有摘要时不显示空的展开按钮。回复完成后展开“已处理”，刷新后应能看到相同摘要。
- 旅行顾问和浮窗默认给推荐、景点介绍、路线亮点配图。景点工具不向模型提供图片地址或配图字段。Java 按完整景点名匹配本轮工具返回的主图，默认精选最多 3 张。明确要多图时最多 8 张，先加载前 3 张，其余由用户展开。明确要图但图片不足或请求超过上限时，在正文中提示，重新打开历史也能看到。只要文字或一般交通、预算问题不配图。
- 回复完成后，前端在净化的正文中匹配景点标题、段落和列表项，每张图只插入一次。同一段介绍多处时采用带名称的图片组，旧版图片字段标记会被清理。仅支持平台深圳 OSS 桶根目录中的 HTTPS UUID 文件名和 JPG、JPEG、PNG、WebP 后缀。前端请求不带来源页的限尺寸缩略图，加载失败不再请求原图。
- 聊天 SSE 的 `complete` 在无图时仍为空字符串。有图时解码外层字符串后得到 `{conversationId, messageId, photos: [{name, url}]}`，编号为字符串。图片与助手消息在同一事务内写入现有 `attachment` 表，历史仅为完成的助手消息返回对应 `photos`。不改表，不把用户上传或历史 Markdown 地址转成配图。旧前端可忽略完成事件中的附加数据。
- 配图回归在前端目录执行 `python tests/chat_photos_browser.py`。默认拦截外网并用合成图片检查景点段落、标题、列表、张家界七景点展开、禁止配图、坏图、重连和旧消息。按下文用独占测试库完成 `tests/replay.py --chat` 后，分别设 `CHAT_PHOTO_REPLAY=1` 和 `CHAT_PHOTO_REPLAY=seven` 执行，可直接回放 Java 生成的 `chufala-web/target/chat-photos.json` 和 `chat-seven.json` 中的 SSE 与历史响应。图片仍由本地测试替代，不验证线上 OSS 可用性。
- 聊天限制 4000 字、3 张不同图片，每张不超过 5 MiB。每条回复最多调用工具 8 次，最多输出 32000 个字符。规划记录节点耗时、排队数量及模型返回的 Token 用量，按 taskId 检索。聊天按 messageId 检索首段耗时和工具调用。

### 可选知识与偏好

同一登录账号使用 `/agent/preferences`。GET 读取 `authorized`、`tags`、`revision`。POST 以 `{"consent":true,"tags":["历史文化"]}` 首次授权，PUT 以 `{"revision":"读取到的版本","tags":[]}` 清除标签，传非空列表可修改。DELETE 撤回并删除整行。禁止在写入参数中指定用户编号。格式错误返回 400，重复授权和过期修改返回 409，重新读取后核对。成功响应禁止缓存。

`POST /agent/plan` 可带 `X-Preference-Revision`。仅当本次未选择兴趣且该版本仍属于本人时，才把已保存的标签作为这次规划输入。版本变化或标签为空会返回业务失败，需重新查看或取消使用。常规请求省略该头。无需启用检索。聊天继续使用原接口、事件及消息恢复流程，见 [M5 隔离回放](M5.md)。

## 预订与退款

网页沿用 `POST /hotelOrders`。签名报价自带 requestId，有效期五分钟。提交失败不确定时，保留同一原文、签名和入住资料重试。重新报价会产生新的预订意图。金额使用十进制，按分四舍五入。

助手工具 `prepareHotelBooking` 使用当前账号资料，只生成草稿。SSE 的 `bookingDraft` 事件包含序列化的摘要，客户端解析事件数据后可读取 draftId、hotelId、roomTypeId、roomType、checkIn、checkOut、roomCount、totalPrice 和 expiresAt（毫秒时间戳）。接入确认卡片时使用服务端事件中的数据，用户明确确认后调用以下接口。

```http
POST /hotelOrders/drafts/{draftId}/confirm
Content-Type: application/json

{"confirmed":true}
```

成功返回待支付订单号。重复确认返回原订单号。草稿过期、房型不可订、价格变化或库存不足时需重新报价。提交成功或报价过期后清理含入住资料的草稿正文。关联消息的请求保留不含签名和入住资料的展示摘要及成功订单号。`GET /agent/chat/{id}` 的助手消息可带 `drafts` 数组，每项包含原卡片字段和可选 `orderId`。

`GET /hotelOrders/refunds` 查询本人待退款和已退款记录。每页最多 20 条，下一页传 `before` 为上一页末条订单号。仅在隔离沙箱中按需设置 `alipay.sandbox-refunds=true`。定时任务会处理库中所有符合条件的酒店待退款记录，间隔至少十分钟重试，最多五轮。结果不明或不匹配时保留待退款状态，超过次数需人工核查。

## 复现

在本目录使用 JDK 21 和 Maven 运行 `mvn test`。默认排除标为 `external` 的真实依赖冒烟测试。30 条参数化用例涵盖常规间夜、约束冲突、缺价、天气不可用、草稿确认和 SSE 重放，分别在 PlanEvaluationTest、ChatSafetyTest 和 ChatStreamManagerTest。模型与渠道使用模拟结果，测试通过不能说明真实模型的路线质量。

[后端 CI](../.github/workflows/backend.yml) 使用独立 MySQL 和 Redis。也可在本机指定以下环境变量后执行相同命令。请只使用专门的测试实例。

| 变量 | 用途 |
| --- | --- |
| CHUFALA_TEST_MYSQL_PORT | 本机 MySQL 8 端口，使用 root 创建并移除随机测试库。分别对网页与草稿发起 20 次并发确认，验证库存、回滚、响应丢失和投递失败 |
| CHUFALA_TEST_MYSQL_PASSWORD | 测试实例密码 |
| CHUFALA_TEST_REDIS_PORT | 本机独立 Redis 端口，使用两个执行器身份模拟心跳消失，核对检查点续跑、历史提交后恢复、取消与重复认领 |

未设置对应端口时跳过相应集成测试。测试不读取业务数据源配置。

交互预算隔离验证同时需要上述 MySQL 和 Redis。执行 `mvn -B --no-transfer-progress -Dtest=BudgetRunMySqlTest -Dsurefire.failIfNoSpecifiedTests=false test`，确认 Surefire 报告有实际执行且零跳过。测试使用随机库、两个 Spring 上下文和合成图回执，覆盖准入、并发、租约、业务事务、过期及事件回读。详见 [P3 验收与交接](../LANGGRAPH_P3_ACCEPTANCE.md)。默认不提供公开试点入口。

[P5b 业务回放](../LANGGRAPH_P5B_ACCEPTANCE.md)在 `chufala-ai` 下执行 `uv run --frozen --group graph-test python tests/budget_replay.py --workflow`，沿用上述三项专用 MySQL/Redis 测试变量。它另建临时 PostgreSQL 并启动带模拟模型的本机 FastAPI，调用离线 Maven 的 BudgetWorkflowReplayIT。仅在独占测试机执行。不要把图服务端口或凭据指向业务环境。

[P6 浏览器回放](../LANGGRAPH_P6_ACCEPTANCE.md)在同样的隔离条件下用 `--browser` 替换 `--workflow`。先构建前端，设置 `CHUFALA_TEST_BROWSER_PYTHON` 为已装 Playwright 的解释器绝对路径，使用本机无头 Chrome。默认使用前端 dist，其他输出目录用相对于前端的 `GUIDE_DIST` 指定。仅测试上下文启用准入、恢复及合成用户名单。普通入口不变。试点 `GET /agent/interactive-plans/{taskId}/events` 使用 Bearer 和字符串游标，等待时结束连接。202 后查快照，只有 COMPLETED 才按 planId 读本人正式历史。

[配置模板](chufala-web/src/main/resources/application.yml.example)中，`AI_BUDGET_ADMISSION_ENABLED=false` 时不注册交互 Controller 与调度器。隔离联调使用独立的单地址 `AI_INTERNAL_URL`、匹配的内部令牌和已初始化的专用图存储。启用准入后，`AI_BUDGET_GRAPH_RESUME_ENABLED=false` 默认阻止图派发和新选择，过期结算与封存保存仍会运行。新建还要满足 `AI_BUDGET_GRAPH_ROLLOUT` 的条件，默认 `off`，`allowlist` 读取逗号分隔的 `AI_BUDGET_GRAPH_USERS`，`percent` 读取 `AI_BUDGET_GRAPH_PERCENT`（默认 0）。收口先关新建，允许原任务按原版本继续。远端不明时保留凭据与任务占用对账，禁止切到普通规划重算。

显式运行 `mvn -B --no-transfer-progress -Dtest=CompatibilityIT -Dsurefire.failIfNoSpecifiedTests=false test` 需要上述两个独占实例以及包含 `9d26361` 的 Git 历史。测试读取基线完整结构，在两个新建的随机空库内分别演练升级和全量初始化，核对列及索引，使用配置模板启动本机 HTTP 服务。测试自行签发合成身份，支付只生成指向回环地址的表单。结束后删除本次测试库。请勿在共享 Redis 上运行，应用会启动定时任务。

[M7 规划回放](M7.md) 需同时设置上述独占 MySQL 与 Redis 变量。在 `../chufala-ai/` 执行 `uv run --frozen python tests/replay.py --workflow`。脚本在回环端口启动 FastAPI 和模拟上游，执行 `WorkflowReplayIT`，含原选点错误、六步恢复和断网验证。普通 Java 单元测试无需 Python 进程。新任务只执行 `python-v2`，旧任务保留给兼容实例。

[M7 聊天回放](M7.md) 使用同一组专用测试端口。在 `../chufala-ai/` 执行 `uv run python tests/replay.py --chat`。覆盖原 Java 入口、真实内部 HTTP 和模拟模型、重连、停止、工具权限、草稿与独立确认。两个聊天入口只续订原消息。Redis 事件已过期或找不到时返回 404，浏览器按本人会话取回保存的正文、状态与卡片。

在同一隔离环境的 `../chufala-ai/` 执行 `uv run --frozen python tests/dual_replay.py --java`，检查两个独立 Python 进程、错投、重启、Java 规划取消与工具回传。可单独执行 `uv run --frozen python tests/dual_replay.py --benchmark` 测量模拟并发，后者无需数据库。仅在本机已运行 Ollama 且已安装 `qwen3:0.6b` 时，用 `uv run --frozen python tests/replay.py --local-qwen` 做本地推理验证，仍需独占测试库。详见 [巩固阶段复验与限制](M7_STABILIZATION.md)。

## 统计日志样本

使用 JDK 21 执行 `java tools/PlanReport.java mock sample.log`。真实模型日志使用 `live`，两个环境分开输入。可在路径后追加每百万输入、输出 Token 的单价，计价币种由输入决定。

工具读取同一时间窗口的 UTF-8 日志，按任务编号合并中断后成功的记录。P95 统计成功执行耗时、聊天首段和聊天完成耗时，规划执行耗时不含排队。新日志另用 `totalMs` 统计从提交到完成的 P95，含排队与恢复等待。同一任务同一模型节点第二次及之后的日志单列重复次数、已知用量和估算费用，同时计入总量。样本成功率只覆盖出现规划完成或中断日志的任务。单次成功成本按记录到的规划调用费用合计除以成功数。使用 Java 侧日志，当前规划只统计 `attractions-v1`。多模型、存在未知用量、无用量或未提供单价时不计算。日志缺行仍可能导致低估。该估算不含聊天费用。

### P7 双实例故障回放

[验收矩阵与回退](../LANGGRAPH_P7_ACCEPTANCE.md)。从仓库根目录准备 JDK 21、Maven、Node、uv、Python 3.12、Playwright 和本机 Chrome。Git 历史需包含 `60e26ca851300710cd068875fbc66472034f771d`。先按前端说明安装依赖并构建，确保 Maven 已缓存测试和打包插件。脚本强制离线打包旧版并运行测试，使用 `mysql`、`mysqldump` 8 客户端和 graph-test 随附的 PostgreSQL 工具。

仅在已核实身份的全新独占回环 MySQL 8 和 Redis 上执行。指定上述 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`，以及 `CHUFALA_TEST_BROWSER_PYTHON` 和可选的 `GUIDE_DIST`。空库检查不能代替实例身份确认。禁止复用有业务数据的库。测试会建删随机 MySQL 库、对临时库注入写入失败、杀掉自建实例并轮换图进程。旧包只在排空后连接恢复副本。结束后销毁专用测试服务，不对共享 Redis 执行清空。

```powershell
Push-Location chufala-ai
uv sync --frozen --group graph-test
uv run --frozen --group graph-test python tests/budget_replay.py --dual --browser
Pop-Location
```

回退先在全部实例关闭交互新建，保留准入、本人查询、原图和正式保存。配置文件变更按部署方式逐实例生效，演练使用测试进程的文件开关模拟同步切换。完整性存疑时再停恢复，核对[只读统计](db/inspection/plan_run.sql)、Redis 占用、任务号、原操作、父链、图代和历史原版。有 UNKNOWN、未确认保存或活动任务时不得直接换成缺少守卫的旧包。保留新表和原始凭据，避免自动重试模型。
