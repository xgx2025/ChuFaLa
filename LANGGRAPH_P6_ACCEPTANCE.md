# P6 交互预算页面与事件验收

**2026-12-27 · 本地隔离通过，止于 P6。** 基线为 `xgx-dev` 的 `60e26ca` 加上保留的 P0–P5b 工作区。默认仍走 `python-v2`，预算试点新建关闭。未提交、推送、部署、放量或启动 P7。

## 1. 从用户入口检查

在[规划页](chufala-frontend/src/views/Guide.vue) `/guide` 填杭州、2030-04-01 出发、两天、必去湖畔展馆、同行总预算 1000 元。直接点「生成我的行程」仍走 `POST /agent/plan`。试点账号可展开「超出预算时，让我选怎么调整」，单独确认同行总额再分步规划。列表与能力分别查询，试点路由不存在时保留原入口。只关闭新建时仍能从「预算任务」找到本人待办。

- [预算卡](chufala-frontend/src/components/GuideBudgetChoice.vue)分开显示草稿版、已调整次数、截止时间、估算时刻、门票、间夜、交通、餐饮、排除项与缺项。按天展示变更前后、保留项目和节省金额。缺价显示已知小计，超支或缺项须明确接受。上限两次，到期向服务端核对。取消需二次确认。
- [状态与恢复](chufala-frontend/src/utils/useInteractivePlan.ts)按账号、登录会话、任务、订阅及序号过滤迟到响应。切号清空视图。预算会话缓存只留创建号或任务、序号和重试键，不存卡片、表单或令牌。创建带 `X-Preference-Revision`，丢回执按 `createRequestId` 查本人任务。页内重试复用原请求，刷新后只查找。决定重试需再次点击，取消复用 `Idempotency-Key`。关闭页面、离线和断流均不代用户取消。
- 202 只表示受理，回执序号作为后续快照下限。409、410、丢响应先核对本人快照。变价使原选择失效，即使回到预算内也要显示新旧估算，按新的 `interactionId`、`baseDraftVersion`、`optionId` 和 `requestId` 明确确认。仅 `COMPLETED` 后按 `planId` 取本人最新正式历史，草稿版与正式版独立。Java 继续负责权限、核价、状态迁移及保存。

## 2. 事件与重连

[控制器](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/InteractivePlanController.java)的 `GET /agent/interactive-plans/{taskId}/events` 使用 Bearer 鉴权。发响应头前先按本人查询，未登录 401、其他人的任务 404。流禁止缓存，异步发送绑定已核验的用户号。[BudgetEvents](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/BudgetEvents.java) 每批调用 [PlanQueries.replay](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanQueries.java) 短事务，事务外发送和等待。

- 每帧 `id` 等于十进制字符串 `eventSeq`，`data` 是 UTF-8 公开快照。`Last-Event-ID` 有效时顺序补发至当前高水位。缺失、格式错误、溢出、等于或超出末尾、落后超过 512 条、事件断档或末帧与当前快照不符时返回 `snapshot`。任务号、状态、草稿版和序号须与已存快照一致。
- 仅排队、运行、保存时继续查询，每 500 毫秒一批，8 秒无进度发注释，单连接超时 90 秒。等待、对账、终态停止追尾。等待不发 `complete`，断流不改任务状态。
- [浏览器](chufala-frontend/src/utils/interactiveProgress.ts)用 `BigInt` 比较序号，丢弃半帧、重复与倒序，任务或编号不符、跳号时查快照。补发遇到等待卡先核对当前交互。15 秒无进展查快照，连续恢复最多 5 次，之后提供手动刷新。回到页面、重新联网、到期均可重新核对。

## 3. 真实本地闭环

[BudgetBrowserIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/BudgetBrowserIT.java) 启动单个 Spring 实例，以随机密码生成两名合成用户。无头 Chrome 经登录页、`/auth/login` 和真实业务 HTTP 进入规划页。静态服务只转发到本机 Spring。独立 FastAPI、MySQL 8、Redis、临时 PostgreSQL 16.2 实际运行，供应商响应由本机模拟。浏览器与数据库在等待、操作后和终态逐次核对。

| 场景 | 页面与存储的共同结果 |
| --- | --- |
| 普通 v2、T1 | Java 图恢复关闭，原入口自动换住宿，990 元保存。模拟旧缓存后重载，按原任务号核实本人结果并清掉旧缓存。未发试点创建请求 |
| T1 换住宿 A | 1440×900 首稿 1110 元，两方向可选、历史 0。换为远湖旅店，990 元，d2，历史 1 |
| T1 换景点 B、T10 | 关闭桌面页，在 390×844 独立浏览器上下文重新登录，从待办选择换景点。收到 202 后离线约 1.3 秒再联网。970 元，保留近湖旅店和湖畔展馆，江南展馆换为河畔展馆，历史 1 |
| 两次上限、T6 | 预算 800 元，先换住宿再换景点。d3 为 850 元，待确认时无历史。1440 明确接受超支 50 元，历史 1。另一笔 320×844 二次确认取消，历史 0 |
| 到期、T6 | 将隔离库任务和交互的期限同时推进至过去，320 刷新显示已过期，无历史。倒计时自动刷新另用浏览器夹具验证 |
| 变价、T4、T12 | 双标签打开 d1，房型 301 从 300 元变为 180 元，同时停新建。原换景点请求触发 d2 重确认，990 元，未消耗调整次数。另一标签的旧卡不能提交生效，两次核对序号均为 18、历史 0。390 重进后新建已隐藏，从待确认卡明确保存，保留江南展馆，历史 1 |
| 正式历史、T11 | B 路径打开费用明细，触发天气刷新，停留时长改为 75 分钟并确认保存。旅行顾问引用、雨天入口和 `/share?id=…` 读取正式第 2 版。另一账号的任务和历史均空 |

**末轮记录。** 共 6 个交互任务，10 次决定 HTTP 请求（含旧卡尝试）、1 次显式取消、14 次订阅。交互历史 4 条，连同 v2 共 5 条，`hotel_order` 为 0。图请求对应 6 次模拟模型调用，连同 v2 共 7 次。PostgreSQL 操作 45 条 `DONE`。下表只保留合成标识及摘要前缀，操作号取最后一次核对的当前操作。

| 场景 | 任务 | 操作 | 快照摘要 | 草稿摘要 | 草稿 | 末序号 | 历史 |
| --- | --- | --- | --- | --- | --- | ---: | ---: |
| A | a3fcb5c0 | 8c3d44ca | a853727be705 | 06c91a1ff0e9 | d2 | 17 | 1 |
| B | fa18c595 | 840cf941 | bb23069f9fea | 16cc3f0113ae | d2 | 17 | 1 |
| 接受超支 | 4cfb3f7c | c77d262d | b00851492243 | b9b78b83054b | d3 | 23 | 1 |
| 取消 | 8df514e0 | 65cb510e | fe69169461dc | 367a0ad027fa | d3 | 20 | 0 |
| 过期 | b9cbda6b | d31ba812 | aa996b95eec6 | e5d154b4139f | d1 | 14 | 0 |
| 变价 | 6dcbc39a | 5c1cc940 | a2fd53620575 | 1a8be5ea2d6f | d2 | 22 | 1 |

六笔首轮均在序号 13 等待，历史 0。A、B 的 14 为受理，15、16 为进度，17 才完成。上限两笔在序号 19 等待。变价重确认在 19 受理，22 完成。每次核对均断言事件行数等于高水位、草稿数等于当前草稿版、完成事件数等于对应历史数。

## 4. 回归与复验

以下各套件分别计数。同一套件多次运行只取末轮结果，前置基线另列。最后的 Maven 报告均零失败、零错误、零跳过。

| 入口 | 结果与覆盖边界 |
| --- | --- |
| [跨端回放](chufala-ai/tests/budget_replay.py) `--workflow` | 实施前 22 项通过。加入鉴权 SSE 后 [BudgetWorkflowReplayIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/infra/budget/BudgetWorkflowReplayIT.java) 23 项通过，117 秒。模拟调用 32 次，图操作 209 条 DONE、1 条 UNKNOWN，后者是刻意丢失模型响应的断言 |
| 同一脚本 `--browser` | 第 3 节 1 项通过，62.83 秒。登录、权限、SSE、确认和编辑通过真实服务，房价、期限、开关由测试进程定点修改 |
| Java 常规测试 | 389 项通过，含存储 22 项、契约 172 项。T4 含相同决定 20 路并发及冲突。T6 含虚拟时间、过期竞争、保存中取消返回 409、取消后迟到结果不写库。T11 跨端回放另验丢提交响应后核对原版、保留正式编辑、雨天提案确认及撤销 |
| v2 与兼容 | WorkflowReplayIT 21 项、ChatReplayIT 12 项、CompatibilityIT 1 项通过。覆盖图能力关闭的旧工作流、原聊天和默认不注册试点路由 |
| Python | pytest 446 项通过。Ruff、Pyright、锁文件、OpenAPI 只读检查、43 份 Jackson 输出回读通过。`openapi-v1.json` 无差异 |
| 前端 | Node 30 项通过。类型检查与构建通过。旧 [guide-browser.py](chufala-frontend/tests/guide-browser.py) 最终构建 1440、390、320 全通过，含提交、恢复、历史、编辑、提案和撤销。[m7_browser.py](chufala-frontend/tests/m7_browser.py) 旅行顾问和悬浮聊天各 1440、390 通过，含失败、停止、回放和报价确认重试。这两组拦截业务请求，确认仅返回合成结果 |
| [浏览器故障注入](chufala-frontend/tests/budget_browser.py) `--mock` | 1440、390、320 通过。空态、错误重试、创建查回、丢决定后原键重试、等待前半帧、重复、倒序、缺口、超出 JS 安全整数的序号、受理后旧快照和完成前丢流。另测静默、缺价、清缓存、重载后同键取消、截止自动查证、跨标签切号、路由缺失和 401。旧游标、等于末尾、损坏事件、越权和 UTF-8 由 Java 层补验 |

**运行条件。** Windows，JDK 21.0.9，Python 3.12.12，浏览器驱动用另一个已装 Playwright 的 Python 3.10 与本机 Chrome，Node 24.19.0。按[后端复现说明](chufala-backend/REGRESSION.md#复现)准备独占回环空库，测试会建删随机 MySQL 库、扫描 Redis。实际使用随机端口、随机口令、临时数据目录，先验证 MySQL 数据目录、Redis PID，清除业务和供应商配置，仅向测试进程传 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD` 和 `CHUFALA_TEST_REDIS_PORT`。图脚本另建临时 PostgreSQL 并校验其数据目录。各轮已关闭自建实例并清理临时库。

**实际命令。** 本机临时包装脚本只负责隔离环境、日志和清理，根目录依次使用 `python -B -X utf8 target/p6_validation.py p5b`、同命令参数 `unit workflow chat compat`、`unit p5b` 和 `browser`。脚本与日志留在忽略目录。可在上述隔离条件下直接使用下列仓库入口。命令按目录归类，先构建页面，再跑浏览器。旧聊天浏览器使用 ChatReplayIT 生成的合成 SSE。

```powershell
$env:CHUFALA_TEST_BROWSER_PYTHON=(Get-Command python).Source
$env:GUIDE_DIST='node_modules/.tmp/p6-guide-dist'
Push-Location chufala-frontend
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
npm.cmd test
python -B -X utf8 tests/budget_browser.py --mock
Pop-Location

Push-Location chufala-backend
mvn -o -B --no-transfer-progress test
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location

Push-Location chufala-ai
uv lock --check
.venv/Scripts/ruff.exe check . ../chufala-frontend/tests/budget_browser.py
.venv/Scripts/pyright.exe
.venv/Scripts/python.exe -m chufala_ai.api.export --check
.venv/Scripts/python.exe tests/verify_budget_wire.py
.venv/Scripts/python.exe -m pytest -q --tb=short
git diff --exit-code -- openapi-v1.json
uv run --frozen python tests/replay.py --workflow -o
uv run --frozen python tests/replay.py --chat -o
$env:LC_ALL='C'
$env:PYTHONUTF8='0'
$env:PYTHONIOENCODING='utf-8'
$env:TEMP=(Resolve-Path .venv).Path
$env:TMP=$env:TEMP
uv run --frozen --group graph-test python tests/budget_replay.py --workflow
uv run --frozen --group graph-test python tests/budget_replay.py --browser
Pop-Location

Push-Location chufala-frontend
python -B -X utf8 tests/m7_browser.py
Pop-Location
```

旧规划页沿用 [P2 复验命令](LANGGRAPH_P2_ACCEPTANCE.md#复验命令) 中的 `python -B -X utf8 -` 回环静态服务片段，使用上述 `GUIDE_DIST`。本次续跑仅补齐最终构建的旧规划和聊天页面回归，保留先前跨端与登录闭环的结果。原始输出在本机 `target/p6-*.log`，截图在 `target/p6-browser`、`target/p6-guide-final`，不随源码交付。

**失败及处理。** 首次沙箱 Redis 出现 WinError 623，改用获准的独占回环进程。SSE 首测中文变成问号，改为明确写 UTF-8 字节并逐帧对照快照。补齐费用组件的工作流类型，修复抽屉过渡后标题焦点、断流测试服务处理客户端断开及测试脚本 Python 版本兼容问题。相关套件已复跑通过。仍有 Maven 日志绑定及 Vite 大包警告。

## 5. 开关、未测项与 P7 交接

[Java 模板](chufala-backend/chufala-web/src/main/resources/application.yml.example) 的 `AI_BUDGET_ADMISSION_ENABLED=false`、`AI_BUDGET_GRAPH_ROLLOUT=off`、名单空、比例 0、`AI_BUDGET_GRAPH_RESUME_ENABLED=false`。[Python 模板](chufala-ai/.env.example) 的 `AI_BUDGET_GRAPH_ENABLED=false`，DSN 空。准入关闭时不注册试点路由及调度。两端沿用 `budget-lg-v1 / 2 / budget-pilot-2`。本阶段未新增运行开关、表或依赖。`uv.lock` 和 `openapi-v1.json` 工作区 Git 对象前缀分别为 `33037d71`、`41f0a7f8`。

1. **本轮判断**　T1、T4、T6、T10、T11 和 T12 的停新建部分在上述层次通过。独立浏览器上下文模拟换设备，视口测试未覆盖实体手机。期限用虚拟时间或测试库推进，未按真实长等待计时。天气只验证入口，未取真实预报。未使用真实账号、线上数据、外部付费模型、真实订单、支付或推送。
2. **回退顺序**　先关闭新建，保留准入、原版查询与恢复。若要停派再关闭恢复，结合[只读统计](chufala-backend/db/inspection/plan_run.sql)、原操作、父链、图凭据及正式历史核对。保留旧制品、表和检查点。排空后再撤准入与图能力。未知结果不得直接重算，旧 `CONFIRM_REQUIRED` 仍隔离对账。
3. **待单独启动**　新对话先复核工作区、开关和修订，重跑单实例基线。按[计划第 8–10 节](LANGGRAPH_PHASE2_PLAN.md)补双进程接管、运行与保存中停新建、图存储中断及恢复、迁移和旧制品回退。未做浏览器运行中杀进程、生产备份恢复、真实成本和容量验证、远端 CI 或灰度。离线可恢复与本地闭环已有证据，业务净收益仍待验证。P7 和真实环境验证均未放行。
