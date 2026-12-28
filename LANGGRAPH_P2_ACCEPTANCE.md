# 预算交互 P2 验收与 P3 交接

**P2 本地契约验收通过，可以开始 P3 的隔离实现。P3 尚未开始。** 基线为 `xgx-dev / 60e26ca`，包含此前未提交的 P0、P1a、P1b 工作区成果。已确定采用 Python LangGraph。本文只确认[计划第 7 节](LANGGRAPH_PHASE2_PLAN.md)的 P2 条件，保留[离线图对照](chufala-ai/experiments/budget/README.md)所记录的写入和存储代价。

当前用户仍从 `/guide` 提交 `POST /agent/plan`，得到字符串任务号，走 `python-v2`、schema 1 和 `/internal/v1/plans/advance`。杭州 1000 元样例仍会自动选酒店 202，估算 990 元后保存。未新增运行时路由、持久层、环境变量读取、生产依赖、页面或模型调用。浏览器协议中的能力值均为合成示例。没有启用灰度、部署、提交或推送。

## 1. 契约入口

| 范围 | 可核对的产物 |
| --- | --- |
| 浏览器和 Java | [浏览器 OpenAPI](chufala-ai/openapi-interactive.json)、[TS 类型和校验器](chufala-frontend/src/api/interactivePlan.ts)、[Java DTO](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/budget/InteractivePlan.java)、[公开报文模型](chufala-ai/src/chufala_ai/api/interactive.py) |
| Java 和 Python | [内部 OpenAPI](chufala-ai/openapi-v2.json)、[Java 内部 DTO](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/budget/BudgetProtocol.java)、[内部报文模型](chufala-ai/src/chufala_ai/api/budget_protocol.py)、[独立 Jackson 配置与金额校验](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/budget/BudgetContract.java) |
| 旧入口与导出 | [旧 OpenAPI](chufala-ai/openapi-v1.json)、[分开导出](chufala-ai/src/chufala_ai/api/export.py)、[AI CI](.github/workflows/ai.yml)、[前端 CI](.github/workflows/frontend.yml)。两份试点文档由模型生成，不向 FastAPI 注册处理函数 |
| 合成输入 | [杭州基准](chufala-backend/chufala-web/src/test/resources/budget/hangzhou.json)、[浏览器消息](chufala-backend/chufala-web/src/test/resources/budget/contract/public.json)、[内部消息](chufala-backend/chufala-web/src/test/resources/budget/contract/internal.json)、[格式反例](chufala-backend/chufala-web/src/test/resources/budget/contract/invalid.json)、[上下文冲突](chufala-backend/chufala-web/src/test/resources/budget/contract/conflicts.json) |

每个正例的 `model` 指明根类型，`body` 是实际 JSON。格式反例以 `sample` 引用正例，按 `path` 替换或增加 `value`，缺少 `value` 表示删去该字段。冲突例单独给出可信上下文与预期错误，禁止把这些上下文字段放进浏览器请求。分支样例可从同一基线分别运行，不能按文件顺序写进同一任务。样例摘要均为固定占位符，不构成核价、权限、去重或图执行凭据。

### 本地测试假设

第 10.2 节建议值可在试点调整，未改变正式规则。调整时同时更新三端校验、样例和导出文档。

- 创建请求保留原表单字段。预算为 CNY 同行总额，单位元，范围 0 至 99999999，精确到分。只有用户显式确认后才能传 `budgetConfirmed: true`。零元表示零上限。占位值、模板、人均金额和聊天文本不能代替确认。后续金额均为整数分。
- 首版取自动换房前的首选酒店 201。已知估算 111000 分，超 11000 分。A 只换一晚住宿，省 12000 分。B 只换一处同日可替换景点，省 14000 分。两项分别得到 99000、97000 分。单方向只发一项，可取消后修改需求。缺价与免费分开，已知小计、缺项、未计入项、采价时间和依据分列。
- 最多两次有效修订。原预算 800 元时 A 后再 B 为 850 元，停在 `WAITING_FINAL`。费用齐全且估算未超预算时，按事前预告交回 Java 保存。仍超支、无可行节省或缺价需用户明确接受原估算，`change: null` 只表示这一项，仍须有效的本轮选项号。接受不创建新草稿。无合法路线返回 `NO_SOLUTION`，不能强存。
- `draftVersion` 从 1 开始，`revisionCount` 从 0 开始，二者独立。刷新后内容没变可以保持草稿号，换中断和交互。变价换草稿并重新确认，不消耗用户修订次数。正式历史只有 Java 核验后的最终结果，首版为 1。

### 两条通信边界

**浏览器只访问 Java。** 计划中的 `/agent/interactive-plans` 有 7 个操作，覆盖能力、创建、本人列表、快照、决定、取消和事件。创建沿用 `X-Preference-Revision`，可按 `createRequestId` 找回任务。创建与决定返回 202，`code=0` 表示受理。决定只传 `requestId / interactionId / baseDraftVersion / optionId / confirmed`。重试复用原请求号和载荷，取消带 `Idempotency-Key`。SSE 每帧以快照为 data，id 等于字符串 `eventSeq`，重连带 `Last-Event-ID`。等待不等于完成。公开消息不含图线程、中断、检查点、用户身份或恢复命令。

| HTTP | 公开 `data.reason` 或内部 `error` | 调用方处理 |
| --- | --- | --- |
| 401 / 403 | `unauthorized` / `not_allowed` | 浏览器按现有令牌逻辑刷新或重新登录，未授权新建不自动回退。内部 401 停止推进 |
| 404 | `not_found` | 其他用户和不存在的任务同样返回，不暴露任务状态 |
| 409 | `request_conflict`、`stale_draft`、`stale_interaction`、`invalid_option`、`saving`、`active_task` | 查本人快照。保存中不宣称取消成功 |
| 409 内部 | `wrong_owner`、`in_flight`、`stale_parent` | 查绑定与原操作，禁止向当前图头盲发旧决定 |
| 410 / 422 | `expired` / `invalid_request` | 等于截止时间也算过期。字段或版本错误停止推进 |
| 503 / 内部 504 | `unavailable` / `deadline` | 结果不明先核实原操作，禁止换键重提或重复推理 |

**内部服务只返回增量。** `GET /internal/v2/capabilities` 声明 `budget-lg-v1 / 2 / budget-pilot-1`、boot 和存储是否就绪。五个 `/internal/v2/plans/*` POST 均要求 Bearer、`X-AI-Owner` 和 `deadlineEpochMs`。身份、令牌、订单和聊天记录不进图输入。内部操作号、epoch、步骤、版本及输入摘要放在 `operation`。图代、服务端线程、预期父检查点和基版放在 `graph`。

- `step` 只允许前五步，`STEP_DONE` 增量和步骤对应。仅选点可带用量。预算改走 `start`，首次父检查点为 null、基版为 0。输入包括已核候选、日程、时刻、锁定项和逐晚房型及价格来源。未知价格显式用 null。
- `resume` 的 `choose` 传中断、交互映射、预览摘要和复核证据。`refresh` 只带中断与新快照，不得带旧选择。`INTERRUPTED` 必须有原因与选项。`READY_TO_SAVE` 仍待 Java 验证和提交。回执带原操作、父指针和新检查点。禁止 Python 直接回调、写历史、报价、扣库存或下单。
- `inspect` 只读查询。仅 `FOUND` 可带匹配回执，其余区分 `NOT_FOUND / IN_FLIGHT / UNKNOWN`。`stop` 按 boot、任务、epoch 与操作匹配，回执只描述信号投递。

## 2. 验收记录

Windows，Python 3.12、uv 0.9.26、JDK 21、Maven 3.9.10、Node 24.19。终态结果如下，各套件计数有包含关系。

| 检查 | 本地结果 |
| --- | --- |
| [Python 契约](chufala-ai/tests/test_budget_protocol.py)及全套 | 143 项契约包含于 402 项通过，零跳过。Ruff、Pyright、三份导出检查通过。FastAPI 旧文档与应用一致，试点路径在现有服务均为 404，内部新请求误投旧 advance 为 422 |
| [Java 契约](chufala-backend/chufala-web/src/test/java/com/hope/chufala/model/dto/budget/BudgetContractTest.java)及全套 | 131 项契约包含于 326 项通过，零跳过。36 份合法消息、93 个格式反例，另核对 9 组冲突上下文和一次批量回写 |
| [Java 回写再由 Python 读取](chufala-ai/tests/verify_budget_wire.py) | 16 份公开和 20 份内部报文全部与原模型一致。额外用本机 jsonschema 的 Draft 2020-12 校验两套文档内的模型、原始正例和回写 JSON。旧 OpenAPI 与 HEAD 的原始 Git 对象号均为 `41f0a7f845322c035aca2d9884721e417dafd692` |
| [原规划入口](chufala-backend/chufala-web/src/test/java/com/hope/chufala/agent/node/WorkflowReplayIT.java)与原聊天 | 规划 21、聊天 12 通过，均零跳过。MockMvc 注入合成身份，真实回环 FastAPI HTTP，模型与外部服务模拟。保留六步顺序、调用数、停止、恢复和杭州自动换房断言 |
| [前端测试](chufala-frontend/tests/interactivePlan.test.mjs) | 26 项通过，零跳过。检查全部 16 个公开正例、47 个公开反例，拒绝内部消息。使用真实 `request.ts` 和模拟 Axios 适配器验证 401 刷新复用请求号、409、业务失败、旧表单与字符串任务号。SSE 大整数游标保真。类型检查、Vite 构建通过 |
| [行程页面](chufala-frontend/tests/guide-browser.py) | 本次构建的 `/guide` 在无头 Chrome 1440×900、390×844、320×844 均通过。检查旧提交、断线、取消、游标恢复及历史找回。拦截业务与站外请求，未验证真实登录 |

### 复验命令

从仓库根执行。使用已就绪的锁定环境和 Maven 缓存。测试用的 uv 缓存设在忽略目录。执行每条命令后核对退出码。

```powershell
$env:UV_OFFLINE='1'
$env:PYTHONUTF8='1'
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p2-uv-cache'
Push-Location chufala-backend
mvn -o -B --no-transfer-progress '-Dtest=BudgetContractTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location
Push-Location chufala-ai
uv run --frozen python tests/verify_budget_wire.py
uv run --frozen ruff check .
uv run --frozen pyright
uv run --frozen pytest -q --tb=short
uv run --frozen python -m chufala_ai.api.export
uv run --frozen python -m chufala_ai.api.export --check
git diff --exit-code -- openapi-v1.json
Pop-Location
Push-Location chufala-frontend
npm.cmd test
npm.cmd run type-check
$env:GUIDE_DIST='node_modules/.tmp/p2-contract-dist'
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
Pop-Location
```

另从 `chufala-frontend` 直接把 Java 回写文件交给 TS 校验器。16 份公开报文均通过，20 份内部报文均被拒绝。以下为本地补充核对，常规前端 CI 独立使用源码中的合成样例。

```powershell
@'
import ts from 'typescript'
import { readFileSync } from 'node:fs'
import { strict as assert } from 'node:assert'
const read = p => JSON.parse(readFileSync('../chufala-backend/chufala-web/' + p, 'utf8'))
const wire = read('target/budget-contract/java.json')
const browser = read('src/test/resources/budget/contract/public.json')
const source = readFileSync('src/api/interactivePlan.ts', 'utf8')
const js = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext }}).outputText
const { interactiveContract } = await import('data:text/javascript;base64,' + Buffer.from(js).toString('base64'))
for (const [name, body] of Object.entries(wire)) {
  if (name in browser) assert.equal(interactiveContract[browser[name].model](body), true, name)
  else assert.equal(Object.values(interactiveContract).some(guard => guard(body)),false,name)
}
console.log('TS verified Jackson output for', Object.keys(browser).length, 'public messages, rejected',Object.keys(wire).length-Object.keys(browser).length,'private messages')
'@ | node --input-type=module -
```

完整 Java 与回放仅在[专用回环 MySQL 8、Redis](chufala-backend/REGRESSION.md#复现)上执行。本次使用新临时目录、随机端口和临时密码，核对 MySQL 数据目录与 Redis PID 后才向测试进程注入 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。未载入真实上游参数。回放会创建并清除随机库、扫描 Redis。两个实例已关闭，临时数据已清理。

```powershell
Push-Location chufala-backend
mvn -o -B --no-transfer-progress test
Pop-Location
Push-Location chufala-ai
uv run --frozen python tests/replay.py --workflow -o
uv run --frozen python tests/replay.py --chat -o
Pop-Location
```

浏览器实跑从 `chufala-frontend` 目录用 `python -B -X utf8 -` 执行以下脚本。沿用上面的 `GUIDE_DIST`，本机需安装 Playwright 与 Chrome。只服务本次构建，端口由系统分配。

```python
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import os, threading, runpy, functools
from urllib.parse import urlsplit
class Static(SimpleHTTPRequestHandler):
    def log_message(self, *args): pass
    def do_GET(self):
        if urlsplit(self.path).path in ('/guide','/share','/flight','/'): self.path='/index.html'
        return super().do_GET()
with ThreadingHTTPServer(('127.0.0.1',0),functools.partial(Static,directory=os.environ['GUIDE_DIST'])) as server:
    os.environ['GUIDE_PORT']=str(server.server_port)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    try: runpy.run_path('tests/guide-browser.py',run_name='__main__')
    finally: server.shutdown()
```

**初次失败及修正**　uv 默认缓存写入失败，改用工作区缓存。Redis 在 Windows 沙箱内报 DLL 重定位失败，改用本机独占回环进程。修正了重名样例、数组下标、Java 类型同名、可选约束解码、Python 可变字段覆写和前端无 DOM 的消息组件模拟。重跑结果见上表。仍有既有 Starlette TestClient 弃用、Maven 依赖版本及 Vite 大包警告。工作流 YAML 在本地解析通过，未触发远端 CI。

## 3. P3 交接与撤回

1. 下一工作包仅做计划第 7 节 P3。先用合成库验证增量、Mapper、唯一约束及独立房型和价格投影，再接任务、草稿、交互、操作、事件、租约、过期与查询。每个新增字段写中文注释。使用假图回执，保持旧 Redis 任务和扫描条件隔离。
2. 按第 5 节及 T4–T7、T10，把上下文反例转成事务测试。本人校验后先查原幂等回执，再核对当前交互和数据库时间。比较任务、版本、epoch、操作、输入摘要、草稿、图代和父指针，拒收迟到结果。状态变化与事件同事务，网络调用放在事务外。Java 保留权限、业务复核、交易和最终历史写入权。
3. 一人一笔、每轮 24 小时、总等待 72 小时、出发日边界及变价重确认沿用第 10.2 节的可调试点假设。停机补偿、正式保留期限、清理、备份责任和生产灰度另行决定。P2 只预留第 9.1 节的配置名，当前未生效。
4. P2 未验证真实鉴权、并发消费、跨库一致性、多进程接管、图持久化、真实模型、真实交易或线上可用性。未重跑 P1b 性能对照、双进程回放、其他检索组合、打包兼容与全套聊天浏览器矩阵。P2 未改这些运行路径，现有证据只覆盖上表。后续 P4–P7 各自验收，不能据此放量。
5. 撤回只需按本包范围移除试点契约、样例、测试与两份新增导出，恢复导出命令、CI、前端测试命令及说明。保留 P0/P1 和旧 OpenAPI。没有数据库、在途任务或前端入口需要回滚。
