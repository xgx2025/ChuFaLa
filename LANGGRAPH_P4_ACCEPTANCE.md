# 预算交互 P4 验收与 P5 交接

**P4 通过本地隔离验收。停在 P4，暂不具备直接进入 P5 联调的条件。** [计划 §10.2](LANGGRAPH_PHASE2_PLAN.md#102-业务与运维待定清单) 中的变价重确认仍需定案。当前仅在独立测试进程启用了内部图。Java 试点调度、公开 API、页面、权限、历史和交易均未接入。沿用 `xgx-dev / 60e26ca` 和工作区已有 P0–P3 成果，未提交、推送、部署或放量。

## 1. 实现与验收边界

- [正式依赖](chufala-ai/pyproject.toml)锁定 LangGraph 1.3.6、PostgreSQL saver 3.3.0、psycopg 3.3.11。pgserver 0.1.4 仅在 `graph-test` 组。主项目 [uv.lock](chufala-ai/uv.lock) 的 Git 对象为 `33037d7125b0772c587e2e15ecf22b750cc17d14`。P1b 实验环境仍独立。
- [开关和初始化](chufala-ai/README.md#可选预算图p4-内部隔离验证)与普通服务分开。关图时没有 v2 内部路由，无需图 DSN，不导入 LangGraph 或 psycopg。原 `/guide`、`POST /agent/plan` 仍走 `python-v2`、schema 1 和 `/internal/v1/plans/advance`。开图但缺库时普通规划、聊天、`/ready` 独立可用。
- [内部路由](chufala-ai/src/chufala_ai/api/budget_http.py)沿用 [P2 报文](chufala-ai/openapi-v2.json)的 `budget-lg-v1 / 2 / budget-pilot-1`，只更新内部文档的启用说明。所有请求检查 Bearer。五个 POST 还须带此次启动的 boot 和单步期限。每个地址一个进程，活动计算最多 8 笔，超出直接 503，单次最多 75 秒，inspect、stop 不占计算名额。8 是本地保护值，未做生产定容。
- [前五步](chufala-ai/src/chufala_ai/budget/service.py)复用选点、排程、天气、距离与住宿计算，直接返回对应增量。[预算图](chufala-ai/src/chufala_ai/planning/budget_graph.py)只核价，不自动换房。逐晚房型采样优先于酒店概览价。选 B 只重排所选日期，保留锁定时刻。按人计票、按房间和晚数计住宿，免费与缺价分开。修订与刷新各限两次，反向改回初版不算新方案。
- [存储](chufala-ai/src/chufala_ai/budget/store.py)使用独立 PostgreSQL。任务级会话锁覆盖所有图代、选点和凭据，saver 只使用持锁连接。断连中断本次执行，不重连续写。事务级连接池不适用。普通 start 只能在第一代新建，线程由受信内部调用方分配 UUID 并绑定任务与图代。数据库唯一约束阻止线程复用、同父分叉和重复步骤。
- [图驱动](chufala-ai/src/chufala_ai/budget/driver.py)在锁内核对版本、最高写入 epoch、操作号、输入摘要、预期父指针、基版、物理检查点父链、历次回执与当前状态摘要。仅向当前等待节点投递已核验的 `Command(resume=...)`。使用同步持久化并读回 `aget_state`，核对实际中断、后继节点和输出。等待结束即释放连接及计算名额。

### 凭据及故障窗口

| 观察到的状态 | 调用方能做什么 |
| --- | --- |
| 没有记录，或仅 RESERVED 且父链完好 | inspect 返回 NOT_FOUND。只有已核实原操作及父状态时才可派发原请求。会话锁被占时返回 IN_FLIGHT，竞争执行为 409 |
| 推理意图已写入 | 选点前提交唯一 callId、模型、提示版本与 UNKNOWN，SDK 关闭重试。每任务至多一个选点操作，换键也不重发。成功后将结构化结果与用量一起封存。有调用但缺用量时返回字段为 null 的 usage，未调用返回 usage=null |
| 供应商丢响应、进程中途退出或超时 | 保持 UNKNOWN，自动重发 0 次。即使明细丢失，任务上的选点号仍阻止重发。意图提交到实际发送之间崩溃也保守视为不明。无法保证供应商恰好计费一次 |
| 已消费决定并落盘，尚未核价 | APPLIED 与本次变化同事务持久化。只读查询保守返回 UNKNOWN。在隔离回放中，重送完全相同的逻辑操作会验证已消费标记和待执行的 review，仅运行纯核价。不能把任意 UNKNOWN 当作可重试信号 |
| 已暂停或完成，回执尚未写完 | CHECKPOINT 与 saver 同事务写入。inspect 只读核实原图头并重建 FOUND。原操作重取或下一次推进时补封存，绝不重发旧决定 |
| 回执已落盘，HTTP 响应丢失 | DONE 复用已存增量。inspect 外层和嵌套 result 均回显请求的当前 epoch，原始回执不改写。只读查询不抬高写入批次，实际认领执行时才抬高。低于已持久化最高批次的旧请求拒绝 |
| 版本不兼容、检查点、父链或回执损坏 | 409 或 UNKNOWN，禁止向当前图头盲发。只有停派、隔离原写者且提供完整已核请求和匹配封存回执后，才可用[离线重建函数](chufala-ai/src/chufala_ai/budget/rebuild.py)在事务内递增一代，使用新线程和独立维护操作号重放纯预算步骤，逐步比对草稿、计数、费用、方向和新中断。原操作记录保留，无 HTTP 重建入口 |
| stop | 仅匹配 boot、任务、epoch、操作、输入摘要、步骤和图引用时投递取消。signalled 只证明发出信号，not_running 不证明远端未执行，错 boot 拒绝。业务取消、过期和晚到结果隔离仍由 Java 仲裁 |

## 2. 本地回归

Windows，Python 3.12.12、uv 0.9.26。使用正式锁和[共享杭州样例](chufala-backend/chufala-web/src/test/resources/budget/hangzhou.json)。[独立 HTTP 套件](chufala-ai/tests/budget_http.py)实际启动两个 Uvicorn 地址及故障子进程，连接本轮独占 PostgreSQL 16.2。核对数据目录后才初始化，重复初始化两次。只由[测试进程](chufala-ai/tests/budget_worker.py)替换 SDK 的 HTTP 传输并注入故障。历史、事件游标及 Java 提交数不适用于此入口。

| 范围 | 实际结果 |
| --- | --- |
| Python | 405 项常规测试及独立 HTTP 套件 31 项通过，均零跳过。Ruff、Pyright、锁一致性、三份 OpenAPI 只读检查、wheel 构建和包内文件检查通过。原 v1 OpenAPI 与 HEAD 同为 `41f0a7f845322c035aca2d9884721e417dafd692` |
| T1 | 两笔各跑前五步并重复请求、查证，再 start 暂停于 111000 分。A 换 202 后 99000 分，B 换 103 后 97000 分并改到 10 点。分别从 d1 到 d2，各一次模拟调用，预算环节 0 次。终点为 READY_TO_SAVE |
| T2 | 111000 分正好达标，110999 分超 1 分，0 为零上限。负数、非整数分、布尔值拒绝且不调模型。4 人 2 房 2 晚住宿 140000 分，部分入住按第 2 晚计 80000 分。零晚、无酒店、免费、缺价均覆盖 |
| T3 | 800 元先 A 再 B，d3 为 85000 分，修订 2 次，INTERRUPTED / limit 对应 WAITING_FINAL。拒绝第三次和已消费的交互，明确接受仍为 d3。另验无合法路线、必去、锁定、无低价备选、价格反转、房型与缺价变化、仅采样时间变化、刷新上限和达标后的保守拦截 |
| T7 | A 停止后 B 恢复，同址重启拒绝旧 boot。两地址 20 路同操作竞争只形成一笔修订，8 个不同任务并发无串号。错进程、错批次与正确 stop 分别核对，旧 epoch、旧父指针、错线程和错版本拒绝 |
| T8 | 在中断后、完成后、修订已落盘后、回执已写后用进程异常退出注入故障。另验 saver 事务中断连、删除头部及祖先检查点、破坏回执与状态摘要。完整合成档案可在第 2 代恢复 d2 后继续 B 至 85000 分，旧代被拒，缺证据不重建，模型增量 0 |
| T9 | 模拟供应商计数后丢响应或杀进程，各只调用一次，跨实例重送未新增调用。结果已持久化再退出可取回。无候选 0 次，缺 usage 保留未知，8 个占用后第 9 个 503，停止释放后可用。超时 504，已发请求保留 UNKNOWN |
| 兼容回归 | Java BudgetContractTest 131 项、36 份 Jackson 回写、前端 26 项通过。关图下旧 WorkflowReplayIT 21 项、ChatReplayIT 12 项通过，零跳过。MockMvc 合成身份、真实回环 FastAPI、独占 MySQL 和 Redis、模拟上游。原杭州自动换房 990 元仍通过。另测关图及开图缺 DSN 下普通规划和聊天 HTTP |

最后一轮独立回放耗时 54.35 秒。A 的合成任务与恢复操作号前缀为 `64e99245 / 1c677113`，d2 摘要前缀 `126f54b3955e359d`。B 为 `51f1277d / 532b12a1`，d2 摘要前缀 `ca5572e0d754973c`。两笔都经过五次 STEP_DONE、INTERRUPTED、READY_TO_SAVE。任务号随机，每次回放会变化。

### 实跑命令

以下从仓库根目录分组执行。首次在缓存缺失时用 `uv lock --default-index https://pypi.org/simple` 和 `uv sync --frozen --group graph-test --default-index https://pypi.org/simple` 解析、安装已批准依赖。下面使用已准备好的环境及本地缓存。

```powershell
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:UV_OFFLINE='1'
$env:PYTHONUTF8='1'
Push-Location chufala-ai
uv lock --check
uv run --frozen --group graph-test ruff check .
uv run --frozen --group graph-test pyright
uv run --frozen --group graph-test pytest -q
uv run --frozen --group graph-test python -m chufala_ai.api.export --check
git diff --exit-code -- openapi-v1.json
uv build --offline --wheel --out-dir ../target/p4-wheel
.venv/Scripts/python.exe -m zipfile -l ../target/p4-wheel/chufala_ai-0.1.0-py3-none-any.whl | Select-String budget
Pop-Location

Push-Location chufala-backend
mvn -o -B --no-transfer-progress '-Dtest=BudgetContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location
Push-Location chufala-ai
uv run --frozen --group graph-test python tests/verify_budget_wire.py
Pop-Location
Push-Location chufala-frontend
npm.cmd test
Pop-Location
```

单独的 PowerShell 会话中运行图回放，使用普通非 root 账号。临时数据库只供独占测试机使用。脚本清除继承的图、数据库和供应商配置，不允许指定现有实例。

```powershell
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p4-uv-cache'
$env:UV_OFFLINE='1'
Push-Location chufala-ai
$env:LC_ALL='C'
$env:PYTHONUTF8='0'
$env:PYTHONIOENCODING='utf-8'
$env:TEMP=(Resolve-Path .venv).Path
$env:TMP=$env:TEMP
uv run --frozen --group graph-test python -m pytest tests/budget_http.py -xvs --tb=short
Pop-Location
```

旧路径回放仅在[独占测试服务](chufala-backend/REGRESSION.md#复现)上运行。使用新临时目录、随机回环端口和随机密码。核对 MySQL 数据目录和 Redis PID 后，只向子进程注入 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。回放会扫描 Redis、建删随机测试库。独占服务已关闭并清理临时数据。

```powershell
Push-Location chufala-ai
.venv/Scripts/python.exe tests/replay.py --workflow -o
.venv/Scripts/python.exe tests/replay.py --chat -o
Pop-Location
```

初次离线缓存缺包，Windows 沙箱内首次回环探测超时。改用工作区缓存、已获准的本机独占回环进程和短超时探测。修正了部分入住测试误用达标上限、类型检查和格式问题。故障测试中的 Uncertain 和 OperationalError 是预期注入，检查了 HTTP 状态、凭据与计数。

## 3. 交接和回退

1. **P5 前决定变价达标如何重新确认。** P2 没有相应等待原因。P4 先占用父指针并持久化 CONFIRM_REQUIRED，保留原中断和草稿，返回 409 stale_parent，inspect 为 UNKNOWN。换键不能绕开。P3 的假回执分支见[原验收](LANGGRAPH_P3_ACCEPTANCE.md)，尚未与此 HTTP 行为对接。不得直接保存、继续旧选择或静默重试。明确交互语义后同步 Python、Java、TS 模型、样例和导出，再做联调。
2. **固定跨端摘要。** [规范化函数](chufala-ai/src/chufala_ai/budget/identity.py)对 Pydantic 补齐默认值后的 JSON 投影按键排序，保留数组顺序，UTF-8、无额外空白、中文不转义，SHA-256 小写十六进制。输入去除 deadlineEpochMs 和 operation 中的 epoch、operationId、inputDigest，保留父指针、步骤和版本。操作号另行绑定。draftDigest 与 evidenceDigest 取整份预算快照，逐晚房价按 hotelId、date 排序，排除 sampledAt，仍校验 checkedAt。预览摘要还绑定逻辑操作、草稿摘要与本次差异。[固定向量](chufala-ai/tests/test_budget_graph.py)以 P2 start 样例为输入。P2 占位摘要、P3 本地摘要不能直接使用，P5 要对齐浮点编码、默认字段、复核证据和接管回显，验证 Java 生成的请求。
3. **保持关闭与可回读。** 停用时关闭 `AI_BUDGET_GRAPH_ENABLED` 并重启，保留专库、旧图制品与凭据。实际有在途时先停派并核对等待、未决推理和已核操作。不得删库、清凭据、切回 v2 重算或重发可能计费的请求。
4. **未验证。** 新路径没有 Java 调度或真实登录，未验跨库原子性、业务提交、SSE、真实浏览器、正式历史、双 Java 接管、生产备份恢复、旧制品迁移、性能与成本。未运行全量 Java、前端构建、其他检索组合、P1b 性能对照或远端 CI。未使用真实账号、线上库、付费模型或真实交易。结论仅覆盖 Python 独立恢复与旧路径回归，不能据此放量。
