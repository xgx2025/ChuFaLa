# 预算交互 P5a 验收与 P5b 交接

**P5a 本地隔离验收通过，具备进入 P5b 的技术条件。停在 P5a。** 工作区为 `xgx-dev / 60e26ca`，保留未提交的 P0–P4 成果。没有提交、推送、部署或放量。两个前置问题见 [P4 §3](LANGGRAPH_P4_ACCEPTANCE.md#3-交接和回退)，后续范围见[原计划](LANGGRAPH_PHASE2_PLAN.md)。

此次验证分两条路径。Java 的 Spring 事务仍使用合成图回执，验证到 `SAVING`，正式历史为 0。独立的 Java 测试类通过 HTTP 调用真实 Python 图，验证到 `READY_TO_SAVE`。两条路径尚未由业务调度器串联。浏览器仍从 `/guide` 提交 `POST /agent/plan`，得到字符串任务号，沿用 `python-v2`、schema 1、Redis 和原六步。

## 1. 变价重确认

这是默认关闭的本地试点规则。沿用 `budget-lg-v1 / 2`，内部图修订升到 `budget-pilot-2`，两份试点 OpenAPI 文档版本为 2.1.0。刷新增加失效交互标识，中断与公开快照增加可空的 `refresh`，旧修订无法安全表达这些语义。能力中的保存策略更新为 `AUTO_IF_COMPLETE_WITHIN_LIMIT_EXCEPT_REFRESH`。初稿及用户主动修订在费用齐全且达标时仍可交 Java 封存。

| 发生什么 | 本地验收条件 |
| --- | --- |
| d1 已等候，用户提交 B | 本人先查幂等回执，再查期限、版本、交互和选项。即使原决定后来失效，同键同载荷仍只返回原受理回执，当前状态取本人快照 |
| 复核首选房价由 300 元降到 180 元 | 原交互和原决定标为 INVALIDATED。新操作基于 d1 原父检查点，仅传中断、失效交互号和复核快照。旧选择不进入 refresh。原草稿与原快照保留，新结果核验通过后才切换指针 |
| 核价 111000 分变为 99000 分 | 仍住 201，原 B 不执行。新增 d2，修订次数仍为 0。新中断、新交互、新选项，状态为 WAITING_FINAL，原因为 price_changed。唯一选项为“确认更新后的估算”，change 为 null，另可取消。refresh 指明父版、原已知金额与变化来源，当前金额、缺项和采样依据见 estimate |
| 用户明确确认 d2 | 新 requestId、interactionId、optionId，baseDraftVersion 为 2，confirmed 为 true。再次复核未变化才发 choose。返回 price_confirmed，草稿与估算保持 d2，不追加 d3。等待中再次变价仍须重新确认。刷新与用户修订分别最多两次 |
| 其他情况 | 仍超预算按可选方向、无可节省或修订上限处理。缺价不能声称达标，明确接受沿用 accepted。无合法路线返回 NO_SOLUTION。仅房价行顺序或 sampledAt 改变不算变价。同价换房仍追加一版。来源区分 nightly_room、attractions、hotels、estimates、weather，不能把刷新记成用户节省 |
| 无法证明结果 | 已发往图但结果不明进入 RECONCILING，禁止自动保存、套用旧选择、换键重放或切回普通规划。图调用前暂时取不到复核数据才沿用 P3 限次重查。旧版本遗留 CONFIRM_REQUIRED 继续隔离 |

`price_changed` 是正常等待原因。旧基版、旧交互、非本轮选项、同键异义分别沿用 HTTP 409 的 `stale_draft / stale_interaction / invalid_option / request_conflict`。本人过期为 410 `expired`。内部错父链、失效交互、证据或操作冲突为 409 `stale_parent`，旧修订或未匹配请求内容的摘要为 422 `invalid_request`，单步期限已到为 504 `deadline`。图不接受浏览器用户身份或交易指令。

可对照 [Java DTO](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/budget/)、[Java 执行事务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanWorkers.java)、[图节点](chufala-ai/src/chufala_ai/planning/budget_graph.py)、[TS 校验](chufala-frontend/src/api/interactivePlan.ts)、[公开契约](chufala-ai/openapi-interactive.json)、[内部契约](chufala-ai/openapi-v2.json)与[共享样例](chufala-backend/chufala-web/src/test/resources/budget/contract/)。代表性样例为 reprice、priceWait、priceCard、oldPriceCard、confirmPrice、priceChoice 和 priceReady。

## 2. 跨端摘要

以 [Python identity.py](chufala-ai/src/chufala_ai/budget/identity.py) 与 [Java BudgetIdentity](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/budget/BudgetIdentity.java) 为准。输入先按类型补默认字段，包括约束、空列表、可空字段、景点时长 60 和 setting 为 unknown。对象键按 Unicode 码点顺序排列，等价于有效 UTF-8 字节无符号排序。保留数组顺序、中文、控制字符转义和浮点类型。无多余空白，UTF-8 编码，SHA-256 小写十六进制。浮点按可往返的最短十进制编码，指数小于 -4 或不小于 16 用小写 e 和带符号的至少两位指数。向量覆盖负零、科学计数、最小正 double、中文与非 BMP 键。

| 值 | 参与计算的内容 |
| --- | --- |
| inputDigest | step、start、resume 的整份已补齐请求，去掉 deadlineEpochMs、operation.epoch、operation.operationId 和 operation.inputDigest。保留任务、版本、步骤、父指针、基版、指令、checkedAt 和请求中实际存在的 sampledAt。inspect 和 stop 使用原操作摘要 |
| draftDigest / evidenceDigest | 完整预算快照，只有 roomPrices 按字符串 hotelId、date 排序并剔除 sampledAt。房型、来源、日期、价格、缺价和 queriedAt 仍参与。复核时间不得早于房价采样，按 UTC 比较至纳秒 |
| previewDigest | 数组依次为操作及 graph 的绑定、草稿摘要、单项差异或 null。绑定只从 operation 去掉 epoch，保留 operationId 和 inputDigest。摘要不替代用户归属、授权、图头或操作唯一性检查 |
| 接管 | 同一逻辑操作保留操作号、摘要、线程、图代、父指针、基版与已冻结的复核时间。inspect 外层和 FOUND 的 result 均回显请求 epoch，原回执保持原批次。只读查询不抬高最高写入批次，执行认领后拒绝旧 epoch |

[两端固定向量](chufala-ai/tests/test_budget_graph.py)和 [Jackson 对照](chufala-backend/chufala-web/src/test/java/com/hope/chufala/model/dto/budget/BudgetContractTest.java)保留 P4 旧投影，旧值只供比较。P5a 的起始请求因图修订改变而换摘要。下列值对应共享样例，HTTP 回放另用随机任务号和线程。

| 向量 | 值 |
| --- | --- |
| P4 start | `64cb4b698144b1fbdb02ce13fe53753f844e08c568f808bd3873594b2a8d9d1b` |
| P5a start | `4dbd50b8faf9070ba5b24cbcb987d0da8ed1c28af04efde521cf36182cefe868` |
| 初稿证据 | `ace7d8cd86fab87679f35c22e0ba2d8281915704a672d1ffee4fd78532ca5006` |
| 降价后证据 | `e1dc968ccabbab025d79e060081fa50251e283b95b8ebb40b157e77ab858b3f5` |
| 新确认预览 | `a17b174d7a1051eed8e897efe7fc4e2fcecee8d807cd0b16ad20353a9503aed4` |

## 3. 实跑证据

Windows、JDK 21、Java 17 编译目标、Python 3.12，uv.lock 的 Git 对象为 `33037d7125b0772c587e2e15ecf22b750cc17d14`。下列通过的测试均零跳过，子集与全套有重叠。

| 检查 | 本地结果 |
| --- | --- |
| P2 与契约 | 公开 19 份、内部 24 份合法报文，格式反例 64 + 62，冲突上下文 9 组。Java 契约 172 项。43 份 Jackson 回写经 Pydantic 逐一回读，并重算请求、草稿与预览摘要。另以 jsonschema Draft 2020-12 校验两套 OpenAPI 对应正例及回写 |
| P3 与 Java | 主套件 389 项，含 [BudgetRunMySqlTest](chufala-backend/chufala-web/src/test/java/com/hope/chufala/infra/budget/BudgetRunMySqlTest.java) 22 项。两个 Spring 上下文、临时 MySQL 8 和 Redis、假图。验证新旧版本、失效、来源篡改、原键重取、旧卡拒绝、同价换房、过期、并发、回滚、事件和接管。降价路径保留两版、只封存 d2、历史 0。未知结果保留 d1 且不可自动认领 |
| P4 与 Python | 常规 446 项，独立 [HTTP 图套件](chufala-ai/tests/budget_http.py) 34 项。Ruff、Pyright、锁一致性及三份导出检查通过。覆盖原 A/B、修订上限、缺价、无解、降价达标、恰好达标后再次换房、过早复核、重启、断连、回执及父链损坏、推理意图不明和离线重建 |
| P5a 真实报文 | [Python 隔离夹具](chufala-ai/tests/budget_java_http.py) 1 项，内含 [BudgetWireIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/model/dto/budget/BudgetWireIT.java) 1 项。临时 PostgreSQL 16.2、三个 Uvicorn 进程。Java 直接发 Jackson 字节，覆盖 step、start、resume、inspect、stop。实际模拟模型调用 0 次 |
| 旧入口 | CompatibilityIT 1 项、WorkflowReplayIT 21 项、ChatReplayIT 12 项、双进程 Java 子集 4 项。另核对 20 次投递、20 次取消、20 次规划竞争、错进程和同址重启。旧杭州回放自动换房至 990 元。v1 OpenAPI 与 HEAD 同为 `41f0a7f845322c035aca2d9884721e417dafd692` |
| 前端 | 27 项、类型检查和 Vite 构建通过。旧 /guide 在无头 Chrome 1440×900、390×844、320×844 通过，业务与站外请求拦截。新卡只验证契约、事件和选择载荷，未做试点页面 |

末轮 Java HTTP 回放耗时 38.90 秒。合成任务前缀 `7f65790b`、刷新操作前缀 `55392abe`。先 FetchCandidates 再独立送入固定 start，d1 为 111000 分。将 201 的逐晚房型改为 499、房价改为 18000 分，倒序传房价行。刷新 epoch 3 在中断落盘、写回执前异常退出。另一进程按原号以 epoch 4 查回 FOUND，d2 摘要前缀 `673844686df1b924`，金额 99000 分。相同操作复取只封存同一中断。epoch 5 新确认后返回同版 price_confirmed，跨进程重取一致。旧批次、换操作号、旧父、旧交互、旧预览、旧证据、变更 checkedAt、旧图版本、篡改请求和过期请求均被拒绝。该入口没有 Java 业务事件或历史，不能据此推断跨库原子性。

## 4. 复验命令与失败记录

从根目录分组执行。依赖已缓存。临时服务由测试夹具自行关闭。先运行 Java 契约测试再回读，图回放的 Windows 环境变量只在单独的 PowerShell 会话中使用。

```powershell
Push-Location chufala-backend
mvn -o -B --no-transfer-progress '-Dtest=BudgetContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:UV_OFFLINE='1'
$env:PYTHONUTF8='1'
Push-Location chufala-ai
uv lock --check
.venv/Scripts/ruff.exe check .
.venv/Scripts/pyright.exe
.venv/Scripts/python.exe -m chufala_ai.api.export --check
.venv/Scripts/python.exe tests/verify_budget_wire.py
.venv/Scripts/python.exe -m pytest -q --tb=short
git diff --exit-code -- openapi-v1.json
Pop-Location
```

```powershell
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:UV_OFFLINE='1'
Push-Location chufala-ai
$env:LC_ALL='C'
$env:PYTHONUTF8='0'
$env:PYTHONIOENCODING='utf-8'
$env:TEMP=(Resolve-Path .venv).Path
$env:TMP=$env:TEMP
uv run --frozen --group graph-test python -m pytest tests/budget_http.py -xq --tb=short
uv run --frozen --group graph-test python -m pytest tests/budget_java_http.py -xsq --tb=short
Pop-Location
```

Java 数据库回归使用本机已有的一次性隔离启动器，就绪后核对 MySQL 数据目录和 Redis PID，仅向测试子进程注入随机回环端口及临时密码。已关闭实例、清理临时库。回放会建删随机库和扫描 Redis，复验时按[隔离说明](chufala-backend/REGRESSION.md#复现)准备独占测试服务及 `CHUFALA_TEST_*`。以下为启动器实际执行的测试命令与前端命令。浏览器使用 [P2 复验命令](LANGGRAPH_P2_ACCEPTANCE.md#复验命令)中的本地静态服务和 Playwright 脚本，沿用下方 GUIDE_DIST。

```powershell
Push-Location chufala-backend
mvn -o -B --no-transfer-progress test '-Dtest=BudgetRunMySqlTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -o -B --no-transfer-progress test
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location
Push-Location chufala-ai
$env:UV_NO_SYNC='1'
uv run --frozen python tests/replay.py --workflow -o
uv run --frozen python tests/replay.py --chat -o
$env:MAVEN_ARGS='-o'
uv run --frozen python tests/dual_replay.py --java
Pop-Location
Push-Location chufala-frontend
npm.cmd test
$env:GUIDE_DIST='node_modules/.tmp/p5a-guide-dist'
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
Pop-Location
```

**失败与处理。** 改动前单跑图套件 `-k test_refresh` 复现原 409 和 UNKNOWN。沙箱 Redis 启动遇到 WinError 623，转用已获准的独占本机进程。新 HTTP 测试首次编译时 InternalError 与 Java 内建类型同名，已限定协议类型。Ruff 检出重复别名，改为 pytest 夹具注册。上述项目已重跑通过。Vite 仍提示部分构建包超过 500 kB。

## 5. P5b 交接与验收门槛

1. 新对话先检查未提交文件与版本，保留关闭状态，重跑上面的跨端回放。前五步的真实候选、偏好与业务投影还未接入。用 BudgetIdentity.step 生成实际报文并在派发前固化原输入、操作与摘要。P3 STEP 的本地排队摘要及本地快照索引不能直接交给图。
2. Java 启动和刷新已绑定完整请求摘要。CHOOSE 的 checkedAt 由复核时数据库时间确定，使用 PlanWorkers.recheck 返回的 Checked.lease 和 Checked.request，原租约摘要不可提交。接管按原号 inspect，核实父链、版本、回执与已存证据。仅凭 UNKNOWN、超时或 stop 响应不能重发。实现真实逐晚复核、独立调度、续约与丢响应对账。
3. 按[计划 §8](LANGGRAPH_PHASE2_PLAN.md#8-验收手册)从真实登录拦截器、Controller、Spring 事务到图和隔离数据库，先验 T1–T11 服务端部分。覆盖 A/B、变价后明确确认和取消、幂等及迟到响应。等待与取消历史为 0，成功保存仅 1 条，编辑后按原始正式第 1 版对账。验证本人权限、事件顺序、故障恢复、推理调用数和关入口后的旧流程。P6 再验新页面与 SSE，P7 再验真实多实例和回退。
4. 回退时保持准入及图开关关闭，停派后核对未决操作，保留两代制品、原表、草稿、凭据和检查点。禁止改版本号套用旧图、删记录、回退到 v2 重算或重放旧确认。此次无表结构与配置变更。
5. 未验证 P5b 业务闭环、试点登录和正式历史、跨库故障仲裁、新页面或双 Java 进程。未重跑 P1b 性能对照、打包迁移、全部检索组合、生产备份恢复或远端 CI。未接真实账号、生产服务、付费模型、订单或支付。单实例业务闭环、多实例业务接管、真实登录与模型效果、扩大试点均未放行。
