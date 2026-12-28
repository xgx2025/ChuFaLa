# P5b 单实例预算规划服务端验收

**本地结论**　[计划](LANGGRAPH_PHASE2_PLAN.md)的 P5b 服务端闭环通过。具备在新对话启动 P6 的条件。本次停在 P5b，未开放新建，未做试点 UI、SSE、双 Java 进程接管或放量。

基线为 `xgx-dev` 的 `60e26ca` 加工作区 P0–P5b 未提交成果。沿用 [P5a](LANGGRAPH_P5A_ACCEPTANCE.md) 的 `budget-lg-v1 / 2 / budget-pilot-2`。Windows，Temurin 21.0.9，Java 编译目标 17，Python 3.12.12，Node 24.19.0。AI 的 uv.lock Git 对象为 `33037d7125b0772c587e2e15ecf22b750cc17d14`。v1 OpenAPI 与 HEAD 同为 `41f0a7f845322c035aca2d9884721e417dafd692`。P5b 无新增表、协议版号或前端改动。

## 1. 入口和数据边界

- [Controller](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/InteractivePlanController.java) 使用 Spring MVC 和 [LoginInterceptor](chufala-backend/chufala-web/src/main/java/com/hope/chufala/interceptor/LoginInterceptor.java)。从校验通过的访问令牌取得本人身份，严格解析表单与决定，拒绝客户端指定归属、价格、图版本或候选。偏好只按有效授权版本取用。Java 负责准入、权限、决定、任务状态、取消和最终保存。
- [投影](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/node/BudgetProjection.java) 从真实景点、酒店、房型 Mapper 和天气服务取资料，按业务规则核对前五步的候选、必去点、编排、天气、时段及住宿顺序。原媒体与预报归属留在 Java。按[逐晚查询](chufala-backend/chufala-web/src/main/resources/com/hope/chufala/mapper/BudgetRoomMapper.xml)选择全程可用的同一房型，检查每日余量及在途预订。按原候选复核，保留原预报快照。采样时刻单独变化不换版，售罄标缺价。预算预估不调用旧自动换房逻辑。模型只选景点，无确认、报价、占库存、订单或扣款权限。
- [独立扫描](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/BudgetScheduler.java) 约每 300 ms 扫到期、待保存、可运行记录，进程内最多 4 笔。仅按已支持的版本认领。单步 75 s，租约 60 s，15 s 续约。[客户端](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/BudgetGraphClient.java) 先校验图存储和进程身份，再按绑定发出请求。图调用不持有 Spring 业务事务。旧 Redis 扫描与新 MySQL 队列分离。
- [执行](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/BudgetRunner.java) 用 `BudgetIdentity.step` 生成前五步实际请求。[任务事务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanWorkers.java) 发出前提交请求、原操作号、摘要及必要的展示资料，[接管回读](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/StepTrail.java) 逐步校验。CHOOSE 只用 `PlanWorkers.recheck` 返回的 `Checked.lease` 和 `Checked.request`。复核的数据库时刻进入摘要。即使价格已改变，已派发操作丢失复核凭据时也不能重新采价覆盖它。
- 接管先用原号、原摘要、当前 epoch 和原父引用 inspect。FOUND 复核后只补缺失提交。NOT_FOUND 还要证明父状态一致，图开始前查上一笔已入账增量，有图头时由 Python 在互斥下核实父链。仅有充分证据的接管允许派发原请求。明确拒绝且查明未执行时结束并释放占用。UNKNOWN、查证不明、旧父或缺证据保留对账，禁止直接重发。stop 尽力投递，不能证明未执行。仅图调用前的采价暂不可用可有限重查。
- [保存](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanSaving.java) 锁定封存任务，核对 owner、epoch、冻结摘要、操作、检查点、快照、草稿与费用。按任务和本人查历史，缺失才调正式 `addHistory`。读 `queryVersion(..., 1)` 比对原版业务内容，排除回填 ID、图片及排版等展示差异。历史、任务完成与唯一完成事件同事务提交。提交结果不明先查账，已回滚仅重试冻结结果。完成后即使手工编辑到 v2，也不覆盖最新内容。

## 2. 实跑拓扑和取证

[隔离脚本](chufala-ai/tests/budget_replay.py) 启动临时 PostgreSQL 16.2 与单个 Uvicorn 进程，独立运行 FastAPI 和持久图。[业务套件](chufala-backend/chufala-web/src/test/java/com/hope/chufala/infra/budget/BudgetWorkflowReplayIT.java) 在单 JVM 中以 MockMvc 经真实 WebConfig、登录拦截器、Controller、Spring 事务代理、MyBatis 和独占 MySQL 8、Redis 执行。用合成 JWT 走请求头，未直接写 ThreadLocal。Java 入口在进程内，Java 到 Python 走回环 HTTP。真实网站登录和浏览器访问试点均未测。

模拟 SDK 的 HTTP 传输并独立计数。天气客户端、无关服务用测试替身，编辑查询回到景点 Mapper。故障注入在测试客户端挂起派发、丢弃已解码的图响应、模拟拒绝或前驱消失，在测试库改变到期时间、库存和凭据，使用触发器及提交后异常检验事务。测试逐例核对预算流程的酒店订单数为 0。旧兼容用例仅在隔离库验证合成预订数据。未使用真实身份、业务库、外部服务、付费模型或交易。

末轮 22 项，109.9 秒，失败、错误、跳过均为 0。PostgreSQL 有 202 笔 DONE、1 笔 UNKNOWN。带 call_id 的操作 31 笔，与模拟供应商记录的 31 次相符。UNKNOWN 来自模型已收请求后丢响应的用例。操作数含五步和预算操作，不等于推理次数。表中仅保留本轮合成数据前缀，重跑会换号。

| 场景 | 任务 / 最后操作 | 快照 / 草稿内容摘要 | 末版与金额 | 末游标 | 历史 / 推理 |
| --- | --- | --- | --- | --- | --- |
| A 仅住宿 | `dd095958 / 6432d44b` | `d8758c32a923 / 915848291af2` | d2，990 元 | 17 | 1 / 1 |
| B 仅景点 | `e9af196e / 14bd7c19` | `70915236bfe6 / 100a3dc3850a` | d2，970 元 | 17 | 1 / 1 |
| 降价后另行确认 | `d3225c66 / 2682da4a` | `487467f7e468 / cacf8d85dd83` | d2，990 元 | 22 | 1 / 1 |
| 两轮后接受超支 | `3d71397c / bbd66661` | `0afc8790fab5 / f0e74fffd4ad` | d3，850 元 | 23 | 1 / 1 |
| 图响应丢失两次 | `09ed28ba / 6521037a` | `42e35e3b8082 / 3917f5517886` | d2，970 元 | 17 | 1 / 1 |
| 提交确认丢失后再编辑 | `45bd8bed / cab6f1cf` | `06f603b51eee / 42f14afdc924` | d2，原版 970 元 | 17 | 1 / 1 |

A、B 的游标 1–12 是前五步和首次预算交替 QUEUED、RUNNING。13 为 choice_required，14 为 decision_accepted，15 为 RUNNING，16 为 SAVING，17 为 complete。变价路径在 15 后由 16–17 排队执行 REFRESH，18 换发 choice_required，19 为新决定，20–22 运行、保存、完成。两次等待均零历史。

另用三天两晚样例验证取消。首晚有房但次晚库存为零的 180 元房型不能入选。原估算 1755 元，上限 1600 元。只恢复第二晚库存后，复核改为两晚均 180 元，d2 为 1515 元，修订数仍为 0。重复取消返回同一回执，随后提交新卡返回 409。自首卡游标续读只有一次受理、三次进度、一次新卡和一次取消，正式历史 0，推理 1 次。

## 3. T1–T11 服务端核对

表中“业务”指本轮 Spring MVC 到 FastAPI。“存储”指同轮 [BudgetRunMySqlTest](chufala-backend/chufala-web/src/test/java/com/hope/chufala/infra/budget/BudgetRunMySqlTest.java) 的两个 Spring 上下文、隔离库和合成图回执。“图”指独立的 [Python HTTP 套件](chufala-ai/tests/budget_http.py) 和 [P5a 跨端回放](chufala-ai/tests/budget_java_http.py)。各层故障覆盖范围不同。

| 编号 | 观察与断言 |
| --- | --- |
| T1 | 旧 WorkflowReplayIT 仍自动换房至 990 元并保存。业务 d1 为 111000 分、两种方向、历史 0。A 换酒店 202 保留景点 101，B 保留酒店 201 换景点 103 并改为 10 点。各追加一版、正式历史 1、推理 1 次 |
| T2 | 业务上限 1110 元直接完成，1109.99 元超 1 分，0 元超 111000 分。负数和三位小数 422 且零调用。零晚 810 元、两间共 1410 元、三天只住第二晚 1455 元。免费与缺票价分别判断。图另验 4 人 2 房 2 晚 |
| T3 | 800 元上限先 A 再 B，d3 为 850 元，修订 2 次，WAITING_FINAL，旧方向 409。明确接受复用 d3，取消则历史 0。房 301 从 300 降至 180 元，原选 B 及交互作废，刷新 d2 为 990 元、修订 0、price_changed。历史仍 0，原键取原回执，旧卡新键 409。新卡确认后保留 101 和 201，只有一条正式历史。另验库存归零、无酒店、缺票价、无候选。图另验锁定、无低价替代、无合法路线、重复修订和刷新上限 |
| T4 | 业务重发创建、20 路同一决定并发及丢回执重取均返回同一受理结果。CHOOSE 仅一笔、草稿共两版。同键改方向和新键抢旧卡返回 409。存储另验 8 路创建和 20 路不同键争同一交互 |
| T5 | 业务缺令牌、错令牌、过期、错误认证类型及刷新令牌均 401。非名单创建 403，乙列表无甲任务，甲的快照、决定、取消、历史和提案确认对乙为 404。伪造字段 422，偏好版本冲突 409，正确授权写入历史。错误内部令牌无法取得进程绑定。本人事件隔离在存储层验证 |
| T6 | 业务截止后决定 410，仅一个 expired。破损等待隔离且不阻塞下一用户。取消时扣住已返回的图响应，放行后仍 CANCELLED、仅 d1、历史 0。SAVING 取消 409。存储另验超过 3 小时等待、24/72 小时与出发日边界、到期并发及取消和封存竞争 |
| T7 | 业务观察到 15 秒续约。同一 JVM 在派发前、选点返回后、CHOOSE 返回后强制租约到期并换持有者。操作号与摘要不变、epoch 加一，实际派发各一次。存储另验双上下文竞争，图另验双地址、错 boot、错投 stop 和重启。未做双 Java 进程业务接管 |
| T8 | 业务在选点和预算返回后分别丢响应，原号查证两次，最终 970 元、推理 1 次。模拟上一笔凭据缺失、错父指针及已发送决定丢失 checked_json 后再变价，均隔离，无新历史。图另验进程退出、断开 saver、损坏和离线重建。Java 未自动跨代重建 |
| T9 | 模拟供应商计数后丢响应，任务 RECONCILING，操作 UNKNOWN，不进自动扫描，历史 0。无候选零调用。业务注入图拒绝后查证未执行及前驱存在才 FAILED 并释放占用。图套件另验真实队列满 503、超时 504 与用量缺失 |
| T10 | 业务读取数据库事件至快照高水位，序号从 1 连续，完成前为 SAVING，complete 仅一次且等于当前快照。存储另验游标缺失、越界、末尾和断档回快照。未实现试点 SSE，半帧、重连、切账号及新页面待 P6 |
| T11 | 业务在 complete 插入时由触发器强制回滚，历史和完成事件均为 0，解除后仅补同一冻结结果。另在真实提交后抛出异常，编辑到正式 v2 后重放保存，按 v1 核对，v2 保留。提案确认及撤销到 v3 不新增推理。关闭新建后原任务仍完成。旧历史空 task_id、Redis 未知任务、旧聊天、提案、报价和订单按对应旧套件回归 |

## 4. 命令、结果与修正

从仓库根目录分组执行，依赖来自本机缓存。通过的测试均零跳过，子集、全套及多轮结果不相加。

| 入口 | 结果 |
| --- | --- |
| 实现前重跑 P5a | pytest 1 项，内含 BudgetWireIT 1 项，46.31 秒。任务 `3e2b4a42`，刷新 `d77bcd21`，d2 摘要前缀 `673844686df1b924`。中断持久化后进程退出，跨进程按原号取回并新确认 |
| Java | Maven 主套件 389 项，含存储 22 项、契约 172 项。契约还单独执行一次。预算业务 IT 单独运行，见第 2 节 |
| Python | 常规 pytest 446 项，独立图 HTTP 34 项。Ruff、Pyright、锁文件一致性、三份 OpenAPI 只读导出检查、43 份 Jackson 输出回读及 v1 差异检查均通过 |
| 旧路径 | WorkflowReplayIT 21 项，ChatReplayIT 12 项。旧双进程 Java 子集 4 项，另核对 20 次投递、20 次取消、20 次规划竞争、错进程和同址重启。CompatibilityIT 普通与打包模式各 1 项，含旧库升级、真实 Spring HTTP 与合成认证，默认无试点路由或试点记录，独立 JAR 用示例模板启动并读回历史 |
| 旧页面 | 27 项，类型检查和 Vite 构建通过。旧 /guide 以无头 Chrome 在 1440×900、390×844、320×844 通过，拦截业务和站外请求。只验原入口 |

**独占条件。** 仅在本地独占测试机以普通非 root 账号运行。依照[后端说明](chufala-backend/REGRESSION.md#复现)准备独立、空的回环 MySQL 8 和 Redis。测试会建删随机库及扫描 Redis。实际用临时目录、随机端口和随机 MySQL 密码，核对数据目录与 Redis 进程号后仅向测试子进程传 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。清除继承的业务与供应商配置。图回放另在 .venv 下自建临时 PostgreSQL，核对数据目录后初始化，Windows 回环使用信任认证。脚本自行传入图端口及临时路径。各轮均关闭专用实例并清理临时数据，不保留凭据。

图套件使用独立 PowerShell 会话，已缓存并安装锁定的 graph-test 组。本轮用 `UV_NO_SYNC=1` 复用该环境。先重跑 P5a，后续再跑图 HTTP 和 P5b。业务脚本实际调用 `mvn -o -B --no-transfer-progress -Dtest=BudgetWorkflowReplayIT -Dsurefire.failIfNoSpecifiedTests=false test`，并在退出前对比 PostgreSQL 与模拟请求计数。

```powershell
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:UV_OFFLINE='1'
$env:UV_NO_SYNC='1'
Push-Location chufala-ai
$env:LC_ALL='C'
$env:PYTHONUTF8='0'
$env:PYTHONIOENCODING='utf-8'
$env:TEMP=(Resolve-Path .venv).Path
$env:TMP=$env:TEMP
uv run --frozen --group graph-test python -m pytest tests/budget_java_http.py -xsq --tb=short
uv run --frozen --group graph-test python -m pytest tests/budget_http.py -q --tb=short
uv run --frozen --group graph-test python tests/budget_replay.py --workflow
Pop-Location
```

其余检查在各自的干净会话执行，先运行 Java 契约再回读。打包验证仅在临时后端副本中进行，复制工程 POM、源代码、测试与 db，排除个人配置，确认 JAR 未包含真实 application 配置，再以 `CHUFALA_TEST_PACKAGED=1` 重跑 CompatibilityIT。复用工作区缓存，无需连接外部服务。

```powershell
Push-Location chufala-backend
mvn -o -B --no-transfer-progress '-Dtest=BudgetContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -o -B --no-transfer-progress test
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location

$env:UV_OFFLINE='1'
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:PYTHONUTF8='1'
Push-Location chufala-ai
uv lock --check
.venv/Scripts/ruff.exe check .
.venv/Scripts/pyright.exe
.venv/Scripts/python.exe -m chufala_ai.api.export --check
.venv/Scripts/python.exe tests/verify_budget_wire.py
.venv/Scripts/python.exe -m pytest -q --tb=short
git diff --exit-code -- openapi-v1.json
$env:UV_NO_SYNC='1'
uv run --frozen python tests/replay.py --workflow -o
uv run --frozen python tests/replay.py --chat -o
$env:MAVEN_ARGS='-o'
uv run --frozen python tests/dual_replay.py --java
Pop-Location

Push-Location chufala-frontend
npm.cmd test
$env:GUIDE_DIST='node_modules/.tmp/p5b-guide-dist'
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
Pop-Location
```

独立打包副本中的命令如下。旧浏览器验证在前端目录沿用 [P2 复验命令](LANGGRAPH_P2_ACCEPTANCE.md#复验命令) 的 `python -B -X utf8 -` 静态服务及 Playwright 脚本，使用上述 GUIDE_DIST。

```powershell
mvn -o -B --no-transfer-progress -DskipTests package
$env:CHUFALA_TEST_PACKAGED='1'
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

**首次失败与处理。** Windows 沙箱 Redis 出现 WinError 623，改用获准的本机独占回环进程。JJWT 写合成 claims 时遇到不可变 Map，改用可写副本。到期夹具首次只改了任务时间，交互与任务不一致，返回 503，后续接管用例超时。正常到期改为同时调整两行，另保留破损等待用例，隔离受影响任务并逐笔扫描。Ruff 检出的未用导入已移除。上述相关套件复跑通过。故障注入产生的 PlanConflict、IO 和事务告警已与相应断言核对。仍有 Maven 依赖及 Vite 大包警告。

## 5. 开关、回退与 P6 交接

[Java 模板](chufala-backend/chufala-web/src/main/resources/application.yml.example)与 [Python 模板](chufala-ai/.env.example)默认关闭。准入 `AI_BUDGET_ADMISSION_ENABLED=false` 时不注册试点路由和调度。新建 `AI_BUDGET_GRAPH_ROLLOUT=off`，用户名单空、比例 0，恢复 `AI_BUDGET_GRAPH_RESUME_ENABLED=false`。Python `AI_BUDGET_GRAPH_ENABLED=false` 且 DSN 留空。仅测试上下文开启准入、恢复、合成用户 allowlist 和独立单地址图。百分比分桶未实际放量。

**收口顺序**　先关新建，保留本人查询、原版本与恢复。需要停派时关闭恢复开关并核对在途操作，过期结算与冻结保存仍可运行。结合[只读统计](chufala-backend/db/inspection/plan_run.sql)、任务原操作、父链、图凭据、Redis 占用及正式 v1 查账。保留旧制品、表、快照、检查点和未决凭据。排空后才统一撤掉准入和图能力。禁止将旧 CONFIRM_REQUIRED 改版重放、切到 v2 重算、用 stop 当作未执行证明或删除未知记录。本轮仅验证停新建后完成既有任务，完整 T12 属 P7。

**下一阶段**　仅在新对话接续 P6，先复核工作区和开关，重跑第 4 节的业务回放。按[浏览器契约](chufala-ai/openapi-interactive.json)接以下入口。

1. `/agent/interactive-plans` 已有 GET capabilities、POST 创建、GET 本人列表（createRequestId 或 cursor）、GET 单任务、POST decisions、DELETE 单任务。普通入口不变。无能力时隐藏新建，原任务仍从本人列表和快照发现。偏好用 X-Preference-Revision。重试复用原键与载荷，取消带 Idempotency-Key。202 只表示受理，冲突和超时先查本人快照。
2. P6 补 `GET /{taskId}/events` 鉴权 SSE。复用 [PlanQueries.replay](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanQueries.java) 的短事务，使用字符串 eventSeq、Last-Event-ID 和快照兜底。断流不取消，等待不发完成。覆盖旧游标、半帧、乱序、双标签、清缓存、切账号和两种宽度。
3. d1、d2、d3 与正式版本分开显示。变价展示前后金额及缺项，price_changed 必须按新 interactionId、baseDraftVersion、optionId 和新 requestId 明确确认。旧 202 不能代替确认。只有 COMPLETED 才按本人 planId 读正式历史。核对 Guide 页的工作流判断、编辑和提案入口，保留原 v2 路径。

**放行判断**　已证明离线图可恢复及跳过已完成步骤，未证明业务净收益。单实例服务端在上述边界内通过。新 UI、试点 SSE 和完整 T10 未测。多实例业务接管、真实登录与模型、完整回退和扩大试点均未放行。未重跑 P1b 性能对照、全部知识检索组合、生产备份恢复或远端 CI。未提交、推送、部署或接入真实业务。
