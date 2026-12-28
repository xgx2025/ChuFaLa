# 出发啦 · 第二阶段 LangGraph 实施与验收计划

评审稿，基于本地 `xgx-dev` 的 `60e26ca851300710cd068875fbc66472034f771d`。承接 [M7 巩固计划](M7_STABILIZATION_PLAN.md) 和 [第一阶段验收记录](chufala-backend/M7_STABILIZATION.md)。已对照《出发啦 · 技术演进路线》。第 2 节记录改造前的现状。

> **执行进度**　P0、P1a、P1b 已完成[预算回放与离线图对照](chufala-ai/experiments/budget/README.md)。LangGraph 技术选型已确认。[P2 契约](LANGGRAPH_P2_ACCEPTANCE.md)、[P3 Java 存储与事务](LANGGRAPH_P3_ACCEPTANCE.md)、[P4 Python 持久图](LANGGRAPH_P4_ACCEPTANCE.md)、[P5a 联调前置契约](LANGGRAPH_P5A_ACCEPTANCE.md)、[P5b 单实例服务端闭环](LANGGRAPH_P5B_ACCEPTANCE.md)和 [P6 页面与事件](LANGGRAPH_P6_ACCEPTANCE.md)已通过本地隔离验收。**当前止于 [P7 故障与回退演练](LANGGRAPH_P7_ACCEPTANCE.md)**。默认仍走 `python-v2`，交互式新建关闭。P8 未放行。

**先做 P0 的预算反例，再做 P1 的离线对照。** 先证明用户能看到未经自动换房的首版，再证明引入图后能跨进程恢复同一次选择。两项都通过，才值得接入业务库和浏览器。默认继续使用 `python-v2`。第二阶段只验证 Python LangGraph，第三阶段再单独评估 LangChain 组件。

## 1. 第一条用户路径

以登录用户甲在「行程定制」提交杭州两日游为例。固定两人、一间一晚、公交、同行总预算 1000 元，天气和候选来自合成快照。两天各一个景点，第一天可替换，第二天必去。酒店 H1 离路线最近，H2 较远且符合人数、日期和房量要求。以下价格仅是测试输入。

| 时点 | 页面和可执行动作 | 后台必须满足 |
| --- | --- | --- |
| 提交 | 显示原任务进度。两处景点票价分别为 100、20 元，首选住宿 300 元，交通 90 元，餐饮 480 元 | 已知费用为 (100 + 20) × 2 + 300 + 90 + 480 = 1110 元。未选 H2，未保存历史 |
| 首版超支 | 显示「超出 110 元」，列出费用依据、估算时间、未计入项和两张卡。A「保留景点，换低价住宿」换成 180 元的 H2，省 120 元。B「保留住宿，换低票价景点」把第一天换成 30 元的备选，省 140 元 | 草稿 d1 和两份差异已封存。等待期间没有运行中的推理、HTTP 长请求或工作线程。只展示预览，未执行任何预订 |
| 稍后返回 | 关闭页面，超过 5 分钟后重新登录，甚至换设备，从「待处理行程」查看 d1，再选 B | 只消费 d1 当前交互一次。生成 d2，合计 970 元，H1 和第二天不变。单独重跑 A 分支应为 990 元，所有景点不变 |
| 保存 | 在按钮上明确提示「调整后估算未超预算且费用齐全时将保存」。完成后进入原行程详情 | 按建议规则只保存选中的结果一次，正式版本从 1 开始。两次点击、响应丢失重发、另一标签页晚选 A 都不能多出历史或修订 |
| 仍超支 | 同样输入改成 800 元。先 A 得 990，再 B 得 850，提示还超 50 元，展示已用 2/2 次 | 停止自动调整，转为「接受当前估算并保存」「取消并修改需求」。等待明确决定，不自动提预算、缩短住宿或开启第三轮 |

**范围**　第一条路径从表单到本人历史闭环。首版先沿用现有选点，图只接管预算评估、分支、等待和有限修订。选择用结构化按钮表达，聊天文字暂不直接触发写操作。普通规划、既有聊天、报价、下单、库存和支付保持原路径。涉及用户选择和自动保存的建议须先按第 10 节定案。

## 2. 基线与证据边界

### 2.1 第一阶段到底验到了什么

本地 HEAD 为 `60e26ca`，父提交为 `6e53f03`，后者是第一阶段改造前的基线。分支相对本地记录的 `origin/xgx-dev` 领先 1 个提交，未查询远端。以下数字来自[巩固验收记录](chufala-backend/M7_STABILIZATION.md)，本次仅核对文档、提交和源码。

| 证据 | 已记录结果 | 不能据此推断 |
| --- | --- | --- |
| 本地与隔离回归 | Python 251 项，含 60 组固定规划，Ruff、Pyright、OpenAPI 一致。Java 192 项无跳过，规划入口 20 项，聊天三种配置各 12 项，兼容包回读和对账、打包 CompatibilityIT 1 项。前端 Node 22 项，构建通过，1440/390 宽度浏览器 26 项 | 外部模型和天气使用合成响应，浏览器拦截请求。未证明真实登录或线上可用 |
| 隔离多进程和检索 | 两个 Uvicorn 进程，工具回传、取消、规划竞争各 20 次，含错投和同址重启，Java 组合回放 4 项。独立 Milvus 35 条合成资料、40 题符合预期 | 不能代替双 Java 实例接管、实际负载均衡、持久化图恢复或生产容量验证 |
| 本机真实模型 | Ollama Qwen 0.6B，6 条聊天、7 次调用，3 完成、3 明确降级，6935 输入和 1373 输出 Token | 仅验证调用链和用量统计，未证明真实规划质量或云端成本 |
| 已有远端真实检索记录 | 正式集合 6 城 16 处 34 条，68 次首位命中且引用匹配，Java 至 FastAPI、远端 Milvus 链路 35 项。业务库隔离，未调用模型，资料未获独立人工签审 | 只覆盖这批资料，未验证生成质量，未变更线上服务部署 |
| 仍待验证 | DeepSeek 和豆包真实推理、账单核对、48 题人工盲评、双 Java 进程故障切换、真实登录浏览器、实际负载均衡和线上观察 | 分项保留待办。规划放量须补齐相关项，聊天、图片和检索的结论独立评审，不能据此退役兼容制品 |

### 2.2 从入口沿代码复查

下文 `F/` 指 [前端 src](chufala-frontend/src)，`J/` 指 [Java 业务包](chufala-backend/chufala-web/src/main/java/com/hope/chufala)，`P/` 指 [Python 源码](chufala-ai/src/chufala_ai)。先看 [README](README.md)、[后端约定](chufala-backend/AGENTS.md)、[前端约定](chufala-frontend/AGENTS.md) 和 [隔离回归说明](chufala-backend/REGRESSION.md)。

| 环节 | 当前实现 | 对第二阶段的约束 |
| --- | --- | --- |
| 表单与入口 | [Guide.vue](chufala-frontend/src/views/Guide.vue) 的 `generateItinerary` 从表单生成 `dayNum` 等字段。[agent.ts](chufala-frontend/src/api/agent.ts) 的 `getTripPlanService` 发送 `POST /agent/plan`，可带 `X-Preference-Revision`，返回 `Result.data` 任务号。普通请求经 `F/utils/request.ts` 增加 `/api` 并处理刷新。占位预算初值 5000，输入可为 0。`F/utils/tripBrief.ts` 能提取部分字段，跳过人均金额 | 当前请求无法区分用户确认、默认值和模板值。不能凭字段存在就进入交互试点 |
| 页面恢复 | `resumePlanningTask` 从 `sessionStorage['chufala:planning-task']` 取单份计划、快照和游标，挂载时恢复。`connectPlanningTask` 用 [authSse.ts](chufala-frontend/src/utils/authSse.ts) 带鉴权和 `Last-Event-ID`，消费 snapshot/progress/complete/failed。最多自动重连 5 次，`recoverPlan` 调 `GET /agent/plan/task/{taskId}` 找已保存结果 | 缓存键未按账号隔离，恢复时先读本地表单。关标签页会失去发现入口。未保存时返回空结果无法区分等待、运行和失效 |
| 登录与归属 | `J/config/WebConfig` 未排除规划接口，`LoginInterceptor.preHandle` 验访问令牌。[AgentController](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/AgentController.java) 从 claims 取 userId，应用偏好版本。[PlanningService](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/PlanningService.java) 校验请求、创建、认领、订阅、取消。查历史同时限定用户和任务，`requireTask` 对他人返回不存在 | 登录身份只能由 Java 解析。异步调度显式传可信主体，不能依赖请求线程或 Python 自报用户 |
| 执行与保存 | [AgentService.planTravel](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/AgentService.java) 按 `PlanStep.next()` 顺推，`begin → advance → checkpoint`。预算完成立即转 Save，Lua 同时置 saving。保存先按任务查历史，再读 `frozen`、`addHistory`、发布完成 | 在 Save 后拦截已晚。进入 saving 后现有取消会被拒绝。不能仅给前端加一张选择卡 |
| Redis 与接管 | [RedisPlanTaskStore](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/task/RedisPlanTaskStore.java) 的 CREATE_SCRIPT 用 `plan:user:{userId}` 互斥，任务在 `task:plan:{taskId}` 和 `plan:active`。VERSION/OWNER 校验 python、python-v2、schema 1、worker、用户、attempt、step。`AgentTask.executable` 也有限制。活动 24h，终态 2h，事件最多 512 条。worker 每 15s 续 60s，`PlanRecoveryTask.recover` 每轮间隔 10s | 非保存阶段从创建算 300s，节点最多 75s，至多两次接管。用户等待不能沿用这些时钟。模型默认 55s，SDK 重试为 0。首步服务失联通常直接失败，已有检查点后遇到 Python 服务不可用可延后接管。现有取消复用 FAILED，不能指望已有等待或独立取消态 |
| 进度流 | [PlanProgressStreamManager.subscribe](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/stream/PlanProgressStreamManager.java) 依据游标重放，失效回快照，定时补送。现有 emitter 超时 300s。取消走 `DELETE /agent/plan/{taskId}` | 断线只结束订阅。等待不能发 complete/failed，也不能依赖 emitter 保活 |
| 内部调用 | [PythonPlanClient.advance/call](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/node/PythonPlanClient.java) 组装投影、核验响应标识、后继、时刻、候选和费用。[api/advance.py](chufala-ai/src/chufala_ai/api/advance.py) 固定 python-v2、schema 1、attempt 1–3。[main.py](chufala-ai/src/chufala_ai/main.py) 的 `run_step` 接收 `/internal/v1/plans/advance`，一次 HTTP 推进一步 | 当前是同步返回增量。进程内 active/stopped 按任务和批次控制，不能充当跨进程交互记录。现有 [pyproject.toml](chufala-ai/pyproject.toml) 未引入 LangGraph 或 LangChain |
| 绑定与回调 | 池模式下 `PythonEndpoints` 与 `bindPython` 绑定地址和启动标识，`X-AI-Owner` 防错投，规划停止走 `/internal/v1/plans/stop`。另一路 [PythonChatEngine](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/PythonChatEngine.java) 在原绑定回传 `/internal/v1/chat/result` 和 `/stop`，`P/assistant/chat.py` 的 Session 在进程内等待工具 | 聊天 messageId、attempt、grant、toolCallId 与规划交互分开。停止回执不代表业务已取消。预算选择不接到聊天 Future |
| 正式历史 | [PlanHistoryServiceImpl](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/PlanHistoryServiceImpl.java) 按任务与本人查重，`findByTaskId` 会取最新版。`queryVersion(...,1)` 读取原始版本。[PlanHistoryMapper](chufala-backend/chufala-web/src/main/java/com/hope/chufala/mapper/PlanHistoryMapper.java) 用注解 SQL。[表结构](chufala-backend/db/chufala_db.sql) 中 `plan_history.task_id` 唯一且兼容 NULL，`plan_version` 按行程版本及提案操作防重，`plan_proposal` 需要已有 plan_id 和唯一 message_id | 保存前的草稿没有正式行程和聊天消息。不得伪造二者。保存后的手动编辑看 `TripEdits.preview/confirm`，雨天提案看 `TripAdjustments.decide` 和 `P/planning/proposal.py` |

### 2.3 哪些节点会改预算

[workflow.py](chufala-ai/src/chufala_ai/planning/workflow.py) 的 `advance` 和 [timetable.py](chufala-ai/src/chufala_ai/planning/timetable.py) 对应下列六步。Java Save 是后续业务操作。

1. `FetchCandidates` 由 Java 并行准备天气、住宿并查询本城景点。Python `candidates` 筛选排序，Java `CandidateFilter` 对照。保留最多 50 个景点和 20 家酒店。
2. `PlanItinerary` 的 `routes → select_attractions → DeepSeek.generate` 是可能付费的一步。候选不足可提前结束。`attractions_v1` 提示包含同行总预算，`rank` 用预算除人数和天数影响排序，`arrange` 已有按日有限修复。预算属于选点参考，不能保证总价达标。每日 repairs、故障 attempt 和用户修订次数分别计数。
3. `WeatherInquiry` 按日期匹配已有预报，缺失保留暂无预报。
4. `DistanceCalculation` 重新排时，由 `TripTiming.project` 等核对，不产生实时交通报价。
5. `RecommendHotel` 的 `nearby_stays` 按位置、连住倾向推荐，未必最低价。核价取每晚第一家。
6. `CalculateBudget` 的 `budget` 加总已知金额，超出时依次把可节省的夜晚换为最低价候选，达标即停。[TripBudget.calculate](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/node/TripBudget.java) 同样会**修改日程里的住宿**。`PythonPlanClient.applyBudget` 比对分项、总额、缺项、间夜、换房标记、住宿列表、差额和建议。仍超支也可保存。只改一端会导致校验失败，两端都不改则看不到原始超支。

| 费用 | 可复算依据 | 需要承认的缺口 |
| --- | --- | --- |
| 预算 | `UserPlanDTO.validate` 要求有限数值 0 至 99999999 元。前端两位小数，历史 decimal(10,2)。Java 当前用 Double 接收，金额按分舍入，Python 用整数分 | 0 并不表示无限制。新协议明确 CNY、同行总额和确认来源，拒绝多于两位的小数、溢出、负数。不要直接比较浮点差额 |
| 门票 | [AttractionMapper.xml](chufala-backend/chufala-web/src/main/resources/com/hope/chufala/mapper/AttractionMapper.xml) 的 `selectAttractionByCity` 取成人票价乘同行人数 | 无儿童和优惠细分，未知与免费不同。缺价记录到具体日和景点 |
| 住宿 | [HotelMapper.xml](chufala-backend/chufala-web/src/main/resources/com/hope/chufala/mapper/HotelMapper.xml) 的 `findTripRooms` 过滤日期、人数和库存，每店选一个可用房型，取房型基础价。按入住含、退房不含逐晚乘房数 | 当前投影没有可逐晚核对的房型 ID、实时价格承诺或锁房。单日零晚正常。需要追踪房型时增独立投影，禁止以酒店 ID 当房型 ID |
| 交通和餐饮 | `TripTiming.ranges/estimates` 按城市、交通方式和人天给区间，取中点。示例交通 15 × 4 × 1.5，餐饮 80 × 4 × 1.5 | 调整景点不等于降低固定餐饮或交通中点。未覆盖往返大交通、所有附加费用和实时成交价。区间和假设随卡展示 |

已知小计大于上限即可说明至少超出多少。小计未超且有 missing 时只能说「已知费用未超，仍有费用待核实」。即便 missing 为空也只说明估算范围内的结果。沿用 `F/utils/plan.ts`、`GuideBudget.vue` 的缺项展示，禁止通过丢弃未知项目获得虚假节省。

## 3. 先做小实验，再决定是否接入

### 3.1 对照设计与停止点

取同一份 `RecommendHotel` 后的快照，固定时钟、规则、候选顺序和选择脚本。抽出无副作用的核价、预览、应用和校验函数，分别由普通 Python 条件分支和 LangGraph 调用。对照组只需测试驱动器，不维护两条线上新链路。保留原 v2 输出作第三份参照，用它判断是否改变了既有行为，不拿自动换房的耗时直接代替人工交互对照。

- 比较两种编排分别需要手写哪些状态、异常恢复和迁移逻辑，统计恢复成功数、额外依赖、每轮存储字节、写次数、纯计算及持久化 P95。用同一批至少 100 次确定性脚本，含正常、二轮、响应丢失和进程重启，分别报告冷启动和稳态。只算机器耗时。
- **准入建议**　每个脚本的草稿、选项、金额、最终动作逐字段相同，重启后无需原进程即可恢复，额外模型调用为 0。演示新增一条「缺价需确认」分支时，图能复用等待与恢复流程，且不需要另一套业务状态机。列出实际减少的定制恢复逻辑、运维增量和失败案例，评审后决定是否继续。
- 如果只是把六个 HTTP 调用包进图里，或仍得在两端分别维护完整控制流，或无法隔离旧写入、储存成本不被接受，停在离线报告。保持 v2，若仍需交互可另评 Java 状态机加 Python 纯函数方案。不要为证明引入成功而先迁移聊天或交易。

### 3.2 建议的图边界

新任务固定 `workflowVersion=budget-lg-v1`、`schemaVersion=2` 和不可变 `graphRevision`。前五步由 Java 按现有顺序调 Python，复用函数和校验，首次到达预算节点时以首选住宿和已核过的日程启动图。图管理「下一步算什么、何时暂停」，Java 管理「谁可以继续、接受哪份结果、是否能提交」。不要让 v2 的 `PlanStep.next()` 和图同时决定预算后的去向。

```text
START → 核价 → 判断
  费用完整且未超 → 返回可保存草稿 → END
  超支且还有次数 → 计算可行差异 → 等待方向 interrupt
    收到有效方向 → 只应用选中差异 → 校验并核价 → 判断
  无可行方向 / 次数用尽仍超支 / 未超但缺价 → 等待人工决定 interrupt
    明确接受当前估算 → 返回原草稿 → END
    取消或修改需求 → Java 终止旧任务，不再推进图
```

1. 首版和修订都使用独立的「只核算」模式，深拷贝日程。保留旧 `budget` 与 `TripBudget.calculate` 默认自动换房语义。复用 `TripAdjustments.recalculate` 保护既选住宿的经验，新增显式策略，不能依靠清空候选碰巧关闭换房。保持原费用分项，另记修订来源和差异。
2. A 只替换可省钱的未锁定住宿，保留全部景点、天数、房数和入住区间，展示距离与连住取舍。B 只替换同日非必去、未锁定的付费景点，保留全部酒店，重排该日时段和相邻路程。按可节省金额（分）、影响范围、稳定 ID 确定顺序。每个方向只给一份可复算预览，不对两个分支分别请求模型。
3. 复查候选归属、避免项、重复 ID、每日非空、必去和锁定项、开放时段、停留、交通、休息、步行上限和入住容量。Java 对比未触及字段及各天摘要，按原快照复算。不接受任意替换后的整份行程。差额非正、引入未知价或违反约束的方向不展示。只有一个可行方向时展示它和人工出口，零个时直接交回用户，不能虚构第二个。首个验收样例必须确有两个方向。
4. 价格和预报均标注快照时间。P3 先为试点补齐房型 ID、采价时间及来源投影，保持 v2 查询契约。建议恢复前由 Java 核对受影响候选的可用性和价格。若选择依据已变，作废旧交互，展示新旧差异并重新确认。同价也要核对房型及日期。复核不可用时提示暂无法验证，保留当前草稿，不用旧价格作成交承诺。刷新时在原等待点消费内部的重新核价指令，禁止携带旧选择。新图输出须经过与首次暂停相同的校验，再发新交互。复核暂不可用时操作进入待核对状态，允许原操作有限重查。限制刷新次数和总期限。预算调整全程禁止生成报价、占库存或下单。
5. 只有 Java 接受一份确实改变行程的修订才增加 `revisionCount`，初始为 0。上限建议 2。超限、重复指纹、无改进都不再试。最后一次用户修订已达标且齐价时仍可保存。等待期间复核引起的版本变化必须重新确认。人工接受超支或缺价须明确显示金额和缺项，保存原预算与差额，不偷偷改预算。重新填表创建新任务，旧回复永久不能作用于新任务。

### 3.3 LangGraph 使用约束

- 采用 Python `StateGraph`，编译时传 checkpointer。图状态只存任务引用、规则版本、核价所需的最小快照、当前草稿号、候选差异、计数、操作号和摘要。先在测试用 `InMemorySaver` 验证分支。跨进程实验建议用独立测试 PostgreSQL 和 [AsyncPostgresSaver](https://reference.langchain.com/python/langgraph.checkpoint.postgres/aio/AsyncPostgresSaver)，单独初始化、迁移和清理。这是新增运维成本，现有 MySQL、Redis 不会自动成为图存储。未经评审不增加正式服务。参见[官方持久化说明](https://docs.langchain.com/oss/python/langgraph/persistence)。
- 一个任务的一代图绑定一个服务端 `thread_id`，正常跨天、跨 Python 进程和跨执行批次保持不变。在独立等待节点只执行一次 `interrupt(JSON载荷)`，恢复时对同一线程传 `Command(resume=已验证决定)`。暂停后要读取中断列表，不能把普通返回当成功。恢复会从被中断节点开头重跑，禁止在中断前做推理、计数、自增 ID 或外部写入，也不要用笼统异常处理吞掉中断。参见[官方中断规则](https://docs.langchain.com/oss/python/langgraph/interrupts)。
- 固定可兼容 Python 3.12 的版本和锁文件，契约测试实际返回结构。建议 `ainvoke(..., durability="sync")`，用 `aget_state` 读回当前检查点、待执行节点和中断信息后再回 Java。这仅控制图的持久化时机，跨库确认另见第 5 节。参见 [ainvoke](https://reference.langchain.com/python/langgraph/pregel/main/Pregel/ainvoke) 与 [aget_state](https://reference.langchain.com/python/langgraph/pregel/main/Pregel/aget_state)。
- 不向客户端暴露内部线程、checkpoint 或恢复命令。普通续跑禁止从旧 checkpoint 任意分叉。[官方时间旅行说明](https://docs.langchain.com/oss/python/langgraph/use-time-travel)指出重放会重新执行后续的模型、API 和中断。节点改名、状态字段变化、序列化升级先跑旧暂停样例，无法兼容时保留原图制品直至排空。

## 4. Java 权威状态与接口草案

P2 的具体报文见[浏览器契约](chufala-ai/openapi-interactive.json)与[内部契约](chufala-ai/openapi-v2.json)。下文描述后续实现的职责和时序。共同执行标识归入 `operation`，图指针归入 `graph`，二者仅用于内部报文。等待时公开选项中的 `change: null` 表示接受卡片当前估算，必须匹配 Java 为本轮签发的选项号。P5a 已更新两份导出和试点规则。

### 4.1 标识和状态转换

| 字段 | 生成及约束 |
| --- | --- |
| `taskId / userId` | Java 分配 UUID，绑定登录本人。所有读写先按二者限定，任何客户端传入的 owner 均拒绝 |
| `draftVersion / baseDraftVersion` | d1 起单调递增，修订只能以当前草稿为基底，旧草稿不可修改。不是正式 `planId / version`。数据刷新若改变内容也生成新草稿，单独标注刷新，不能重置修订次数 |
| `interactionId / optionId` | Java 每次等待生成新交互，映射服务端图中断和候选差异摘要。即使草稿未变，重发不同选项也换交互。方向枚举不能跨交互通用 |
| `requestId / operationId` | 客户端每次明确操作生成一次 UUID，网络重试复用。Java 为一次逻辑运算生成稳定操作号，接管不换。内部请求还带输入摘要和父检查点 |
| `epoch / workerId / leaseUntil` | Java 调度获得执行权时增加 epoch，隔离旧 worker。故障重试次数、用户修订次数和每次图调用的技术步数各自设上限 |
| `graphGeneration / checkpointId / eventSeq` | 第一项只在受控重建时递增。第二项由图存储产生，只供核对。第三项是 Java 单任务递增事件号，前端按字符串传输，三者不能互换 |

| 当前状态 | 允许的触发及目标 | 禁止行为 |
| --- | --- | --- |
| QUEUED | 创建事务完成或接受选择后入队，调度器带锁认领为 RUNNING | 未提交即发起远程调用 |
| RUNNING | 前五步按节点落进度，图返回后经核验转 WAITING_CHOICE、WAITING_FINAL 或 SAVING。可确定的无解或失败转 FAILED，不确定转 RECONCILING | Python 直接改变用户终态 |
| WAITING_CHOICE | 有效方向原子占用交互并转 QUEUED。明确放弃转 CANCELLED，期限到转 EXPIRED | 后台自动选择、心跳失效接管、计作超时失败 |
| WAITING_FINAL | 只接受当前估算并排队完成图，或取消、过期。无后续修订边 | 上限后再提交方向、自动重试求解 |
| SAVING | 冻结唯一结果，提交历史后 COMPLETED。结果不明先 RECONCILING | 取消成功、重新计算或换草稿 |
| RECONCILING | 按异常来源查图、推理凭据或历史，能证明结果则按原操作继续，确定无法恢复则明确失败。保存不明时锁定，人工对账 | 盲目重推理、覆盖新版本或倒回 v2 |
| COMPLETED / FAILED / CANCELLED / EXPIRED | 只读、同请求回执和按期清理 | 迟到响应复活任务 |

QUEUED 和 RUNNING 也允许显式取消。取消与封存用同一行锁仲裁，先取消则递增 epoch、拒收晚到结果，再尽力通知原进程。先封存则返回保存中。过期与选择使用数据库时间，在同一事务判定 `now < expiresAt`，边界相等算过期。所有终态只记一次。

### 4.2 浏览器只访问 Java

P5b 已接入独立资源 `/agent/interactive-plans`，沿用 `Result` 信封、HTTP 状态和 `code == 0` 成功约定。下表相对该前缀。老 `POST /agent/plan` 的字符串返回、任务查询、取消及 SSE 不变。客户端先探测能力，不能把旧客户端送到可能暂停的工作流。

| 方法与路径 | 契约 |
| --- | --- |
| GET /capabilities | 返回本人能否新建、能否处理已有待办、预算口径和上限。未开放时隐藏新入口。服务端创建时再次校验 |
| POST 根路径 | `{requestId, plan, budgetConfirmed:true}`。plan 与现有表单字段一致，保留偏好 revision 头。返回 202 和 `{taskId,workflowVersion,status,eventSeq}`。同一创建请求重放取原任务，禁止再次套用变化后的偏好 |
| GET 根路径 | 可按 createRequestId 精确检索。按本人查运行、等待、对账和最近结束的任务，游标分页，返回任务号、目的地、更新时间、状态和到期时间。和正式历史分栏，不依赖本地缓存 |
| GET /{taskId} | 权威快照含状态、阶段、eventSeq、草稿版本、修订次数和上限、截止时间、可执行动作。等待时含 interactionId、费用、缺项、差异与 optionId。完成后含字符串 planId 和正式版本 |
| POST /{taskId}/decisions | 只收 `{requestId, interactionId, baseDraftVersion, optionId, confirmed:true}`。202 表示已受理，返回 operationId 与受理版本。接受当前估算也必须是此交互签发的选项 |
| DELETE /{taskId} | 带 `Idempotency-Key`，重复取消返回原回执。保存中返回 409 和可查询状态。重新规划须另行明确提交 |
| GET /{taskId}/events | P6 已实现。带鉴权与 Last-Event-ID。每帧 data 为公开快照，id 为字符串 eventSeq。等待时停止追尾，连接断开不取消 |

HTTP 401 重新登录，403 表示本人无新建权限，404 统一处理不存在和不属于本人，409 表示冲突、旧版本、选项已失效或同键异义，410 表示本人的等待已过期，422 表示字段或约束错误，503 表示暂时无法受理。提供稳定原因码与可读提示，测试 `request.ts` 的非 2xx 分支、业务失败和刷新重试。网络超时先查本人任务，必要时携原 requestId 重发。不得自动换键或重提普通规划。

### 4.3 内部协议

建议新增 `/internal/v2/plans/{step,start,resume,inspect,stop}` 五个 POST，使用独立 Pydantic 模型和 Java DTO。保持内部 Bearer、进程绑定、能力协商和明确的单步截止时间。能力响应声明支持的 workflow、schema、图修订和存储可用性，普通 v2 健康状态独立。

- 公共字段包含 taskId、workflowVersion、schemaVersion、graphRevision、epoch、operationId、stepId、inputDigest、deadlineEpochMs。图请求追加 graphGeneration、服务端 threadId、expectedCheckpointId、baseDraftVersion。首次允许无父检查点。用户身份、令牌、订单、聊天全文不传图。
- `step` 只允许前五步，复用 `workflow.py` 计算与 `PythonPlanClient` 校验，拆开当前对 Redis、固定 step.next 和 schema 1 的依赖，禁止把新版本伪装成 v2。第 5 步完成后进入图。`start` 传固定候选、时刻、住宿、费用和约束。`resume` 只传 Java 选定的交互映射、预览摘要和必要的复核证据。
- 返回原操作标识、父子 checkpoint、草稿摘要、增量、费用和用量，结果类型限定 STEP_DONE、INTERRUPTED、READY_TO_SAVE、NO_SOLUTION。中断必须包含原因和选项，不能同时声称完成。Java 逐项复算并拒绝不允许的状态跳转。Python 没有公开回调权，沿用请求响应，丢响应通过只读 `inspect` 查证。
- `stop` 只作用于匹配的任务、epoch、操作和 boot。401、422 和契约不符停止推进，409 区分 wrong_owner、in_flight、stale_parent，先查状态。网络超时、5xx 及丢回执按第 5 节处理。内部错误不得将原始提示词、凭据或堆栈透给浏览器。

## 5. 存储、幂等与故障恢复

### 5.1 一份业务事实，两个版本各走自己的路径

**建议试点把新任务的权威记录放在 Java 管理的 MySQL。** 原因是用户可能过夜再选，决定、草稿和最终历史需要事务约束。原 v2 任务继续由 Redis Lua 管理。新任务不写旧 `plan:active`，不放宽旧 VERSION，不把旧 checkpoint 转成图。以下为逻辑表草案，提交迁移前按真实负载评估快照大小。

| 逻辑表 | 必要字段和约束 | 用途 |
| --- | --- | --- |
| `plan_run` | task_id 主键，user_id、create_request_id、request_digest，唯一 (user_id,create_request_id)。保存版本三元组、输入及前五步快照、status、step、epoch、worker、lease_until、python_binding、当前操作、草稿指针、交互、修订次数、graph_generation、checkpoint_id、event_seq、运行耗时、到期时间、最终摘要及 plan_id。索引 (user_id,status,updated_at)、(status,lease_until)、(status,expires_at) | 本人查询、抢占、扫描和保存依据。队列以已提交状态为准，进程内通知仅加速 |
| `plan_run_draft` | 主键 (task_id,draft_version)，唯一 (task_id,source_operation_id)，保存父版本、快照、内容摘要、候选版本、缺项和差异 | 只追加，不覆盖旧版。候选大字段按快照号去重 |
| `plan_run_interaction` | interaction_id 主键，task_id、base_draft_version、原因、选项快照、图中断引用、过期时间、状态及 consumed_operation_id。任务行只指向一个开放交互 | 条件消费 OPEN，失效保留原因，旧卡片只读 |
| `plan_run_operation` | operation_id 主键，唯一 (task_id,request_id) 和 (task_id,logical_key)。存动作、规范化请求摘要、预期父状态、阶段、受理回执、结果摘要、重试次数和下次检查时间 | 用户决定以交互为逻辑键，前五步以节点及输入代次为键。技术接管复用原操作 |
| `plan_run_event` | 主键 (task_id,seq)，唯一 (task_id,operation_id,event_kind,ordinal)，事件载荷、时间和可投递标识 | 状态变化同事务追加。提供有序 SSE 和崩溃补发，不以 Redis 发布成功作为落库条件 |

通过新增 Mapper、对应 SQL 与事务服务实现。同步 [完整建库脚本](chufala-backend/db/chufala_db.sql)、[增量目录](chufala-backend/db/migration) 和 [升级说明](chufala-backend/REGRESSION.md)，每个新增字段写中文注释。增量只加表和索引，先验空库与已有 v2 数据的升级。完整脚本会删表，只用于新建隔离空库。

**同一用户的并发策略须显式确定。** 建议试点沿用一人一笔未结束规划，暂停释放算力，仍保留业务占用，页面提供继续或取消。新表加可空唯一 `active_user_id`，终态置空。两种创建入口在所有 Java 实例升级后共用按用户串行的准入检查，同时检查新活动记录和旧 Redis 占用。先在同一用户的数据库锁内检查，新任务只提交 MySQL，旧任务仍以原 Redis NX 取得占用，锁释放后才派发。取锁、查库或 Redis 结果不明时暂停新建并对账。严禁旧实例绕过守卫。回滚先排空再撤守卫。若业务希望等待时另开任务，需另定配额和多任务列表，不能仅删除用户锁。

### 5.2 接受一次选择的事务顺序

1. Java 解析本人、校验字段，按任务和本人锁定记录。**先查幂等回执，再检查当前交互**。同键同规范化载荷直接回原受理结果，附当前快照查询位置，即使任务已前进。相同键更换方向、版本或交互返回 409。
2. 新请求检查状态、到期、baseDraftVersion、interactionId、optionId、允许动作、修订上限。原子更新 OPEN 为 CONSUMED，受影响必须恰好一行。同一交互不同键同时提交只允许一个获胜，其余 409 并刷新。唯一键竞争回读已有行，不能覆盖。
3. 同事务插入操作、保存回执、转 QUEUED 并写事件，提交后才调度。网络调用和数据库行锁不重叠。恢复前复核快照，若选项过期则将该操作记为失效，发行新交互，修订计数不变。
   - P5a 本地规则下，依据改变时作废旧交互和原决定，保留原受理回执。新 REFRESH 操作引用原图头、失效交互号和复核快照，不能带旧选项。有效刷新追加草稿，旧版不动。公开 `refresh` 展示父版、原已知金额和变化来源。采样时间或房价数组排序单独变化不换版。
   - 刷新后齐价且达标进入 `WAITING_FINAL / price_changed`，只能取消或选择本轮唯一的“确认更新后的估算”。新决定用新基版、新交互、新选项和新请求号。复核未再变化，才可接收同版 `price_confirmed`。再次变化重走刷新，最多两次。仍超支、缺价或无解按原规则，结果不明先对账。
4. worker 短事务认领，比较状态和 epoch，落绑定和租约，再出事务调用 Python。回来时同时比较任务、工作流版本、worker、epoch、操作、父草稿、输入摘要、父 checkpoint、当前状态和租约。旧 worker 即使返回相同内容也没有写权。接管者只能对照原操作凭据重新核验。
5. Java 核验通过后在一个事务内追加至多一版、更新图指针与计数、创建下一交互或封存、写操作结果和事件。若相同操作已提交则只读回，若同号异摘要则隔离。拒绝无故跳版、篡改未选分支和客户端提供的价格。
6. SAVING 单独短事务锁 task，核对封存摘要、owner 和 epoch，查 `plan_history(task_id,user_id)`。无记录才复用 `addHistory` 保存，绑定 planId、COMPLETED 与事件一起提交。唯一冲突核对原始第 1 版和封存字段，排除回填 ID、展示字段，不能用已被编辑的最新版误判。提交结果不明只查账。后续正式编辑和撤销继续走 `plan_version`。

### 5.3 图检查点与 Java 如何对齐

P5a 固定 `budget-lg-v1 / 2 / budget-pilot-2` 和[跨端摘要规则](LANGGRAPH_P5A_ACCEPTANCE.md#2-跨端摘要)。接管保留操作号、输入、基版和父指针。Java 对 CHOOSE 使用复核后返回的租约与请求，不能使用认领时的临时摘要。只读 inspect 的外层与 FOUND 内层都回显当前请求 epoch，不修改原回执，也不授予执行权。

Python 只在专用中间库保存图和操作结果，不可访问 Java 业务表。按 `(taskId, graphGeneration, operationId)` 唯一记录输入摘要、预期父指针、处理状态和输出，绑定 graphRevision。线程内跨进程串行，建议同一数据库会话持有线程级互斥并绑定 saver 写连接，连接丢失即中止，禁止自动重连后沿用旧执行权。保存本代最高 epoch，拒绝更旧请求。验证连接断开、锁竞争和旧实例复活。如果无法保证同一线程只有一个写入者，禁止放量。

每次推进前先查操作结果并在锁内比对当前图头。命中同操作同摘要则返回已存结果。图头变化时绝不对最新中断盲发旧 resume。图状态写入操作号、输入摘要、父指针及已消费的交互。中断或结束后读回快照，持久化回执再响应。图和 Java 之间没有分布式事务，以下窗口必须分别注入故障。

| 故障窗口 | 恢复动作 | 可验收结果 |
| --- | --- | --- |
| Java 受理后崩溃，图未收到 | 扫描 QUEUED 或过期租约，inspect 确认未执行且父状态匹配，再发原操作 | 不要求用户第二次选择 |
| 图已中断或完成，写操作回执前崩溃 | 在互斥下核对任务、图代、父链、操作号和摘要，从确切图状态重建回执。若只到中间节点，先核对已消费标记，只继续可证明安全的纯计算 | 不把同一决定应用到下一轮。无法证明则隔离 |
| Python 已回执，Java 未提交或丢 HTTP 响应 | inspect 原操作并取已持久化增量，Java 重新复核后条件入账 | 增量最多入账一次，不重发 resume |
| Java 已提交，SSE 丢失或图存储落后 | 从 Java 快照和事件恢复 UI。先阻止下一次图推进，比较检查点和已接受操作链 | 不回滚已接受选择，不依赖前端补写 |
| 检查点缺失、损坏、图升级不兼容 | 优先找回匹配原图。仅在拥有完整 Java 已核快照及规则、且原写者隔离后，增加 graphGeneration，以新 thread 从最近已核草稿重建纯预算等待，逐项比对并重绑中断。已受理操作按原号对账，禁止重新选点 | 旧代不能提交。缺证据则 RECONCILING，提示恢复中，人工处理，不静默重开 |
| 历史插入后连接断开，或保存和取消竞争 | 按任务号、本人、原版摘要对账。已存在只补完成凭据，查明事务未提交才可重试同一冻结结果 | 最多一条正式历史，绝不同时显示取消成功和已保存 |

### 5.4 运行、等待和调用次数

- 建议以数据库时钟为准，初稿活动时间上限 300s，每次选择后计算上限 75s，单节点不超过 75s，整任务活动总额另限 450s。入队和接管消耗当前阶段预算，保存对账单独计时。每个操作最多接管两次，租约 60s、15s 续约，定时分页扫描，认领先增 epoch，旧批次无法续约。双实例都可扫描，只有条件更新获胜者派发。
- WAITING 不进入运行扫描，清除执行绑定和租约，关闭当前请求。建议每轮等待 24h、任务总等待不超过 72h，跨天仍需核对出发日期。过期任务由专门扫描器转 EXPIRED 并释放占用，读取和提交时也检查期限。对账积压超过 5 分钟告警，保存结果不明不能因 TTL 消失。
- `WorkflowReplayIT.unconfirmedSelectionMayRepeatButCandidatesNeverChange` 已明确 v2 未确认选点可能重复。试点在模型前以稳定 `taskId + PlanItinerary + 输入摘要 + 模型/提示版本` 申领唯一推理操作，不能含 epoch。Python 先持久化调用意图，完成后存结构化结果、callId 和用量再返回。重复命中复用，执行中只查询。已发送但是否完成未知时停止自动重发，记录 UNKNOWN，能查询供应商时先核实，无法核实时由用户明确决定是否重新发起可能计费的新任务。不能保证外部调用恰好一次。
- 预算预览、选择、恢复、重建和保存均不得再调模型。图中禁止写业务库、执行报价或订单工具。关闭隐式重试，超时停止原绑定仅作尽力通知。正常固定样例全任务模型调用 1 次，候选不足 0 次。分别记录逻辑操作、实际请求数和缺失用量。
- 数据最小化，日志只记脱敏关联号、版本、阶段、摘要、耗时和原因。建议终态事件可重放 2h，终态后 7 天内保留交互回执和必要对账信息，按审批期限清理草稿、图线程和推理缓存。清理前确认无在途、待对账或回退依赖，过期后不能将旧请求当新决定。正式历史依现有规则保留。设置清理失败和孤儿线程巡检。

## 6. 页面、重连和保存后兼容

1. 在 `F/api/agent.ts` 加独立类型与接口，`Guide.vue` 拆出交互任务状态管理和预算选择组件。登录后查本人列表，恢复先读服务端。退出、账号变化、401 和组件卸载关闭流并清除敏感视图，作废旧异步响应。只缓存按账号隔离的任务号、游标和待确认请求号。若创建响应丢失且无任务号，允许按创建请求号查询本人任务，避免再次发起。现有单键缓存也要防止切号后先显示上一人的表单。
2. 事件按 taskId 和 seq 去重。建议 snapshot、progress、choice_required、decision_accepted、complete、failed、cancelled、expired。订阅先取一致的状态和高水位，正常游标补发后继续追尾。无游标、越界、断档或历史已裁剪时发当前快照。游标等于末尾且正等待或已终结时仍返回权威状态。客户端解析并应用成功后再保存游标，快照不得覆盖更新版本。
3. 收到等待事件或等待快照后展示可比较的方向卡片，含改动日期、保留项、住宿或景点、节省额、结果估算、缺项、有效期和次数。停止进度动画，正常关流，保留待办，不触发 `finishPlanningTask` 和自动重连。焦点移到标题，窄屏按同一顺序排列。有两个可行方向时同时显示两张卡。提交期间禁用按钮，失败保留选择。后台其他设备已处理时，页面重新激活、倒计时结束或提交冲突均重新查询。
4. 活动中断线用原 ID 和游标退避恢复。建议连续 15s 无新游标先查快照，发现等待或终态立即切换。区分主动暂停、页面离开、令牌失效和网络中断。仅用户主动取消才 DELETE。扩展 `authSse.ts` 的停止条件时保持旧调用默认值。受理后先查快照再按需重订，防止极快完成时漏掉终态。
5. 正式输出保留真实 workflow 和现有 VO 所需字段。显式更新 `Guide.vue.hasSchedule`、`TripEdits.project`、`TripAdjustments`、`PlanHistoryServiceImpl.getPlanContentById` 中限定 python-v2 的判断，按已验证的兼容工作流和字段放行。验证本人历史、预算抽屉、分享快照、手动编辑、聊天引用、雨天提案、撤销和天气刷新。禁止把未保存草稿当成可分享行程。

## 7. 可独立提交的工作包

每行是一个可单独评审、默认不改变现网行为的提交单元。大项可按契约、实现、故障用例继续拆分，每次合入都须保持旧回归可跑。**P0 → P1 是第一道决策关口。** 在此之前不改业务表和公开接口。

| 包及依赖 | 交付顺序与主要位置 | 单包验收与撤回 |
| --- | --- | --- |
| P0 固定参照，无依赖 | 在 `chufala-ai/tests/test_workflow.py`、`J/` 对应测试的 `PlanEvaluationTest` 和两端共用的合成样例中固定第 1 节输入，分别存原始与自动换房后预期。冻结基线版本、时钟、候选、模型响应、调用计数 | 先复现旧路径得到 990 而非 1110，再断言原始住宿和缺项。用新增期望展示失败，提交可通过的旧行为特征测试。撤回仅移除新增测试 |
| P1a 纯计算，依赖 P0 | Python 与 Java 分开抽出只核价策略，新增 A/B 预览、单差异校验和人工决定样例。保留 v2 默认入口，检查深拷贝 | 第 1 节金额、原对象不变、两端金额精确到分且一致、旧 60 组和自动换房反例保持一致。可独立退回原策略 |
| P1b 离线图，依赖 P1a | 在隔离实验中固定 LangGraph 和 saver 版本，写普通分支对照、图驱动器、计时和重启脚本。先内存，后独立持久库，故意杀掉进程后从另一进程恢复 | 交付第 3.1 节对照报告、依赖树、升级及清理演练、采用或停止建议。未通过就停在此包，不把实验依赖合入运行环境 |
| P2 契约，已通过本地验收 | [共享样例](chufala-backend/chufala-web/src/test/resources/budget/contract/)、Java DTO、`P/api` 模型、TS 类型与错误码。旧版、内部图与浏览器分别导出，CI 检查导出和 Java 回写 | [验收与交接](LANGGRAPH_P2_ACCEPTANCE.md)。旧版 OpenAPI 无差异，旧入口回归通过。未开放路由，业务值限本地试点 |
| P3 Java 存储，已通过本地验收 | [独立增量](chufala-backend/db/migration/20261226_plan_run.sql)、房型采价、双路径准入、任务/交互/操作事务、租约、过期扫描、事件和查询。假图演练至封存，原 Redis 扫描隔离 | [P3 验收及 P4 交接](LANGGRAPH_P3_ACCEPTANCE.md)。T4–T7、T10 的存储部分和升级唯一约束通过。守卫默认关，回退保留表和[只读对账](chufala-backend/db/inspection/plan_run.sql) |
| P4 Python 持久图，已通过本地验收 | [预算图](chufala-ai/src/chufala_ai/planning/budget_graph.py)、[专库和凭据](chufala-ai/src/chufala_ai/budget/)、[内部 HTTP](chufala-ai/src/chufala_ai/api/budget_http.py)。独立初始化，默认关闭 | [P4 验收与交接](LANGGRAPH_P4_ACCEPTANCE.md)。T1–T3、T7–T9 的 Python 部分通过，旧规划及聊天不依赖图存储。试点未接 Java |
| P5a 联调前置契约，已通过本地验收 | 三端变价重确认、共享样例、OpenAPI、摘要向量、Java 存储与图独立验证 | [P5a 验收与 P5b 交接](LANGGRAPH_P5A_ACCEPTANCE.md)。真实 HTTP 仅由测试类调用。旧修订隔离并保留原制品，默认关闭 |
| P5b 跨端执行，已通过本地隔离验收 | 真实候选、逐晚复核、快照和摘要绑定，Java 认领续约、查证、取消、正式保存与编辑。本人列表、快照和决定经登录拦截器与事务代理 | [P5b 验收及 P6 交接](LANGGRAPH_P5B_ACCEPTANCE.md)。单 JVM 到独立 FastAPI 和三套临时存储。T1–T11 按服务端适用范围分层验证，旧 v2 与聊天通过。新建默认关闭 |
| P6 页面与事件，已通过本地隔离验收 | [规划页](chufala-frontend/src/views/Guide.vue)接入本人列表、快照和鉴权 SSE。独立确认总额、比较选项、换卡重确认、明确接受或取消，完成后读取本人最新历史 | [P6 验收与 P7 交接](LANGGRAPH_P6_ACCEPTANCE.md)。T1、T4、T6、T10–T12 按本阶段范围验证。1440、390、320 宽度，双标签、跨会话和切账号。停新建仍能处理原任务 |
| P7 故障与发布演练，已通过本地隔离验收 | [进程回放](chufala-ai/tests/budget_replay.py)、真实页面登录、双 JVM 与双 Uvicorn、租约竞争、原操作查证、停新建、备份恢复与旧制品回退。同步模板、说明、CI 和巡检 | [P7 验收记录](LANGGRAPH_P7_ACCEPTANCE.md)。T1–T12 分层覆盖，18 笔交互，11 笔完成各一条历史，2 笔故意隔离。第 9 节真实验证与产品决策未完成，维持关闭 |
| P8 分支扩展，依赖 P7 放行 | 每次只增加第 10 节一个场景，单独开关、题集、失败回放和复盘 | 收益不足或任一底线退化时单独停止该分支，原路径不变 |

### 第一笔提交的操作清单

1. 从 [现有预算测试](chufala-ai/tests/test_workflow.py) 的 `test_adjust_only_until_limit_and_keep_all_activities` 和 [PlanEvaluationTest](chufala-backend/chufala-web/src/test/java/com/hope/chufala/agent/node/PlanEvaluationTest.java) 复制最小结构，新增共享合成夹具。实际 ID 用数字字符串，例如景点 101、102、103，酒店 201、202。固定未来日期、开放时段、足够停留时间和坐标，确保 201 确实排第一。
2. 输入 `routes=[["101"],["102"]]`、`stays=[["201","202"]]`、`budgetCents=100000`，交通和餐饮为 9000、48000 分，101/102/103 票价为 10000/2000/3000 分。先保存不可变副本，分开断言旧输出 99000 分、首选 202、hotelAdjusted 为真，原始估算 111000 分、首选 201。
3. 在 [WorkflowReplayIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/agent/node/WorkflowReplayIT.java) 的测试结构外另建预算回放套件，先复现普通入口已保存、无法等待。不要改掉 [replay.py](chufala-ai/tests/replay.py) 对原六步与调用数的断言。P1 用离线驱动断言等待，P5b 从完整入口核对历史行数由旧路径的 1 变为新路径的 0。

## 8. 验收手册

### 8.1 先验证已有入口

下列命令是完整回归清单，P2 实跑范围见[验收记录](LANGGRAPH_P2_ACCEPTANCE.md)。使用干净测试副本、已准备好的锁定环境、Python 3.12、JDK 21、Maven 和符合 `package.json` 的 Node。PowerShell 从仓库根目录运行。只给该测试进程注入独占回环 MySQL 8 和 Redis 的 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。脚本会建删随机库、扫描活动任务。先核验实例身份，不能只凭端口存在。移除真实外部配置，模型、天气、支付、邮件均用假服务。环境不满足不执行相应集成项，列为未验证。

```powershell
git rev-parse --short HEAD
Push-Location chufala-ai
uv run --frozen ruff check .
uv run --frozen pyright
uv run --frozen pytest
uv run --frozen python -m chufala_ai.api.export --check
git diff --exit-code -- openapi-v1.json
Pop-Location

Push-Location chufala-backend
mvn -B --no-transfer-progress test
Pop-Location

Push-Location chufala-ai
uv run --frozen python tests/verify_budget_wire.py
uv run --frozen python tests/replay.py --workflow
uv run --frozen python tests/replay.py --chat
uv run --frozen python tests/dual_replay.py --java
Pop-Location

Push-Location chufala-frontend
npm.cmd test
npm.cmd run build
python tests/m7_browser.py
Pop-Location
```

逐条检查退出码、跳过数和 Surefire 报告，失败即停。OpenAPI 的 `--check` 只读核对三份文件，去掉参数才写出。回读前先跑 Java 契约测试。浏览器脚本依赖 Playwright、Chrome、构建产物和回放夹具，只验证拦截响应。完整兼容检查再按 [AI CI](.github/workflows/ai.yml) 执行关闭资料的聊天回放、打包 CompatibilityIT，按[巩固记录](chufala-backend/M7_STABILIZATION.md) 区分隔离资料、真实资料与真实模型。任何缺少的依赖或未运行的组都不能写成通过。

### 8.2 新增验证入口和执行次序

P1b、P4、P5a、P5b 和 P6 的图回放均自建临时 PostgreSQL。P5b 和 P6 还要求显式指定独占回环 MySQL、Redis，脚本只向子进程传入临时 `CHUFALA_TEST_GRAPH_PORT` 和 `CHUFALA_TEST_GRAPH_TMP`。禁止回落到业务服务。P7 必须先核实是全新独占实例，要求包含基线提交的 Git 历史及 MySQL 客户端工具。缺测试服务时 CI 应失败。

| 工作目录 | 执行命令 | 必须产生的证据 |
| --- | --- | --- |
| chufala-ai/experiments/budget | `uv run --frozen python -m pytest -q` 和 `uv run --frozen python compare.py` | P1b 已交付的独立环境，见[实验说明](chufala-ai/experiments/budget/README.md)。核对原分支与图的逐步记录、重启恢复和金额差异 |
| chufala-ai | `uv run --frozen --group graph-test python -m pytest tests/budget_http.py -q` | P4 已交付。检查真实内部 HTTP、独占图存储、断连、进程退出、重建、错投、调用去重和关图回归。Windows 设置见 [P4 验收](LANGGRAPH_P4_ACCEPTANCE.md) |
| chufala-ai | `uv run --frozen --group graph-test python -m pytest tests/budget_java_http.py -qs` | P5a 已交付。Java 生成请求直达 Python，刷新落盘后杀进程，原号查证、旧版拒绝和重新确认。无 Spring 调度或历史写入 |
| chufala-ai | `uv run --frozen --group graph-test python tests/budget_replay.py --workflow` | [P5b 已交付](LANGGRAPH_P5B_ACCEPTANCE.md)。临时 PostgreSQL、真实 FastAPI 和模拟模型，离线 Maven 调 BudgetWorkflowReplayIT。核对登录、操作父链、事件、调用数、等待及正式历史 |
| chufala-frontend | `npm.cmd test`、`npm.cmd run build`、`python tests/budget_browser.py --mock` | P6 已交付。合成故障、重试、等待与切号，截图写入仓库根目录下的 target/p6-browser |
| chufala-ai | `uv run --frozen --group graph-test python tests/budget_replay.py --browser` | [P6 已交付](LANGGRAPH_P6_ACCEPTANCE.md)。另指定安装 Playwright 的 CHUFALA_TEST_BROWSER_PYTHON 和构建目录 GUIDE_DIST。单 JVM 和独立 FastAPI，合成账号从登录页进入，浏览器操作与存储同时断言 |
| chufala-ai | `uv run --frozen python tests/budget_replay.py --dual --browser` | [P7 回放](LANGGRAPH_P7_ACCEPTANCE.md)。先 `uv sync --frozen --group graph-test`。两个 JVM、两个 Uvicorn、共享隔离库和回环代理，合成账号经真实登录页、业务 HTTP 和 SSE。CI 显式加 `--group graph-test` |

现有 `WorkflowReplayIT.setup` 通过 ThreadLocalUtils 注入 claims，手工组装服务。P5b 另用 MockMvc 和合成 JWT 通过 LoginInterceptor，真实 Spring 事务代理验证锁和回滚。P7 在两个 Java 进程中使用合成登录会话。真实账号验证仍需另行授权。复用 `PlanRecoveryRedisTest` 的多页未知任务与竞争认领用例，`AgentProgressReplayTest`、`PlanProgressStreamManagerTest` 的游标回放，以及 `TripEditsTest`、`ChatReplayIT` 的正式编辑和聊天回归。

每轮记录提交与锁文件版本、开关、实例拓扑、用例号、脱敏任务与操作关联号、状态/游标序列、草稿摘要、历史行数、实际模型请求数和异常。以数据库断言与用户所见同时成立为通过。

### 8.3 测试矩阵

| 编号 | 操作或故障注入 | 通过条件 |
| --- | --- | --- |
| T1 首版及两条路 | 三次独立提交第 1 节样例，分别走 v2、试点 A、试点 B。先验证首个等待再做选择 | v2 保持自动调整。试点等待时 111000 分，历史 0，两个不同差异。A 为 99000，B 为 97000，最终各一条历史、一份 d2、一次模型调用 |
| T2 边界核价 | 上限等于 1110、少 0.01、0、负数、三位小数、多人多房、零晚、部分入住、免费和缺价 | 等于不超，差一分即超。非法输入不得调用模型。零值和未知分开，Java/Python 分项及差额一致，缺价不得宣称预算达标 |
| T3 有限修订 | 800 元先 A 再 B，额外伪造第三次。再测试无酒店、仅必去、无低价备选、未知票价、重复方案、恢复前价格或库存变化 | 850 元时停在 WAITING_FINAL，修订为 2，历史 0。仅明确接受后写 1 条，取消则 0。不可行时不虚构节省，变价即使达标也必须换交互后重新确认。P5b 增验首选住宿降为 180 元，d2 为 990 元，原选择失效、历史仍为 0，确认后只有一条正式历史 |
| T4 并发和幂等 | 同一创建键重发，20 路相同决定并发，丢首次回执，换键抢同一交互、同键更换选项、d2 后再选 d1 | 任务 1、胜出操作 1、该交互新增草稿至多 1。原键重取回执，冲突 409。旧回复不能影响新任务或新版 |
| T5 身份与伪造 | 乙枚举甲的查询、SSE、选择、取消和正式历史。无令牌、过期令牌、错偏好版本、伪造 owner、价格、候选或图版本 | 无令牌 401，他人资源 404，列表无他人数据。旧偏好提示重新确认。越权与无效输入无状态、用量和交易变化 |
| T6 等待与竞争 | 虚拟时钟越过 300s、2h、等待截止前后和出发日。并发提交选择与过期，取消与保存竞赛 | 等待不被运行超时结算，到期只一方胜。无残留占用，保存中不能取消，取消后无迟到落库 |
| T7 双实例 | A 暂停，关闭原进程，由 B 恢复。再让两个 Java 同时争抢过期租约，注入旧 epoch、错误 boot、同址重启和错投 stop | 同一时刻只有当前批次能提交，正常恢复沿用同一图线程。旧响应零写入，stop 未确认单列。另测不同用户任务并发无串号 |
| T8 两套记录失步 | 逐个在第 5.3 节窗口杀进程，断开 saver 写连接，删隔离样例检查点，加载不兼容图 | 有凭据只补缺失提交，无凭据隔离。重建不发起模型请求。旧图、旧代、旧父指针不可覆盖 |
| T9 推理不确定 | 供应商计数器加一后丢响应。另测结果持久化后丢内部响应、首次无候选、队列满、节点超时 | 前者 UNKNOWN 且自动重发 0 次，后者复用已存结果。未调用与用量缺失区分，队列失败可见且不永久占用 |
| T10 SSE 与浏览器 | 在等待前、提交后、完成前断流，注入半帧、乱序、重复、过旧游标、等于末尾、静默。关闭标签、清缓存、切账号再返回 | 只恢复本人当前卡片，单次提交，不误取消、不无限重连。终态丢失查快照。两宽度都能完成或明确退出 |
| T11 保存和兼容 | 提交后丢 DB 响应，再手动编辑到正式版本 2，重放旧完成回执。穿插旧引擎、未知协议、历史空 task_id 和旧客户端 | 任务历史 1，原版可读，最新编辑保留。原 Redis 任务、未知字段和活动分数不被新扫描改动。原聊天、提案、报价确认和订单回归通过 |
| T12 灰度回退 | 运行中、等待中、保存中各留一笔，关闭新建，再模拟图存储不可用、恢复旧制品 | 无新增试点，原任务能处理或明确进入对账，新普通任务可用。旧制品能读正式结果，未发生交易副作用 |

关键断言应由回放脚本自动执行。以下是建表后在隔离库用绑定参数查询的示意。T1 的 B 路径在暂停、完成、重复回复后，三行读数依次为「1、0、0」「2、1、1」「2、1、1」。

```sql
SELECT COUNT(*) FROM plan_run_draft WHERE task_id = :task;
SELECT COUNT(*) FROM plan_run_interaction WHERE task_id = :task AND status = 'CONSUMED';
SELECT COUNT(*) FROM plan_history WHERE task_id = :task AND user_id = :owner;
```

操作级验收再跑一次人工路径。甲在 1440 宽度登录，提交样例，看到 d1 后关闭页面。停掉原 Python，在 390 宽度另开登录会话，确认待办仍有两张卡。选择 B 后立即断网，恢复网络并重试同一决定。检查正式版本 1、金额 970 元、H1 和第二天，回到旧页尝试 A。随后以乙登录，核对看不到甲的任何表单、草稿或历史。最后按 800 元重做两轮，分别验证接受和取消。

## 9. 开关、放量和回退

### 9.1 分批启用

Java [配置模板](chufala-backend/chufala-web/src/main/resources/application.yml.example)中 `AI_BUDGET_ADMISSION_ENABLED=false` 默认不注册交互路由和独立扫描。P5b 已接入 `AI_BUDGET_GRAPH_ROLLOUT=off|allowlist|percent`（默认 off）、`AI_BUDGET_GRAPH_USERS`（默认空）、`AI_BUDGET_GRAPH_PERCENT=0` 和独立的 `AI_BUDGET_GRAPH_RESUME_ENABLED=false`。空名单无人入选，比例按稳定用户分桶，只影响新任务。恢复能力按已创建的版本选择，不能因用户移出名单而消失。P4 已接入 `AI_BUDGET_GRAPH_ENABLED=false`、`AI_BUDGET_GRAPH_DSN`（默认空），见 [Python 模板](chufala-ai/.env.example)。开启后才注册内部路由并单独声明图存储就绪状态。不可复用已退役的 Java 推理开关。

1. **全关部署**。先验证备份可恢复、应用增量表、初始化专用 saver，再部署同时支持两套协议的 Python、Java 和前端。核对所有 Java 已具备准入守卫和新结果读取能力。普通 v2 回归无变化，缺图配置时普通规划和聊天正常。
2. **离线和隔离**。只把已授权的合成快照送入对照，不双发真实选点。P1b 和 T1–T12 全通过，再单独批准真实模型与测试账号小范围验证。未获准或样本不足时保留隔离结论。
3. **内部白名单**。先单地址，再验证同址重启和两个 Java、两个 Python 经目标负载均衡切换。真实登录验证两账号、跨设备、真实可用的候选与授权模型。人工复核费用、缺项、选择可理解性及实际调用凭据。
4. **扩大预算试点**。建议从白名单到符合条件用户的 1%、5%、20%，每档独立评审。每档至少 50 个可比完成或明确结束的任务，观察至少 24h 并覆盖完整等待过期窗口。另列未结束和放弃人数，不能从成功率中悄悄删去失败或过期样本。量不足延长。连续 7 天稳定后再决定是否扩大到更多预算用户。普通任务始终有 v2 路径。

### 9.2 用哪些数据决定继续

复用 `J/agent/AiEvents`、`P/telemetry.py`、`P/report.py` 和 [报表测试](chufala-ai/tests/test_report.py)。按 taskId 汇总所有轮次，按 operationId 区分逻辑步骤，按 eventId 去重、callId 计实际调用。记录入队、工具/快照、模型、图执行、checkpoint、等待、接管、保存和首屏展示时间。人工等待从机器耗时剔除，另报端到端日历耗时。模拟、真实、不同模型和价格窗口分组。缺 usage 或价格必须展示覆盖率和未知成本。

| 决策项 | 建议门槛 |
| --- | --- |
| 业务安全 | 候选合法、锁定项、可复算金额、明确确认和版本归属 100% 正确。越权、重复写入、静默换分支、错误成功、已知硬约束违规、重复付费重试和交易副作用均为 0，任何一次即停 |
| 恢复可靠性 | 隔离矩阵全部通过且关键项零跳过。真实有效决定中，按原草稿恢复到唯一下一状态的比例建议 ≥99%，每个异常都能对账。取消、过期、无解、人工接受超支分列。待核实的保存记录不能带入下一档 |
| 行程质量 | 沿用第一阶段建议，固定 60 组全部符合预期，需要结构化生成的请求成功率 ≥98%，预标可行任务中完整可用率 ≥95%。另记有两种真实选项的比例、达标率、主动接受超支率、用户放弃原因。按可行性分层，不能把少报费用计为改善 |
| 代价和收益 | 对比同模型、候选、日期范围和负载的 v2，首版机器耗时 P95 和每成功任务完整推理成本建议 ≤110%。首次展示、决定至下一状态 P95 分开报。预算轮额外推理为 0。同步列 saver 运维、存储和清理成本。与无图同功能对照相比，至少有可重复的恢复或扩展收益 |

这些是待批准的阈值，不是已有成绩。每档附原始分子、分母、等待队列年龄、失败样例、回退耗时和负责人结论。样本少时即使零失败也不足以证明稳定。没有可比费用、恢复能力或用户收益证据时，不扩大试点。

### 9.3 现场回退顺序

1. 发现越权、错版、金额不一致、重复执行或图状态分叉，先把新建设为 off。新提交明确提示当前为普通规划并让用户确认，不能在交互请求失败后偷偷改走 v2。保存实例版本、脱敏操作号、事件序列和待办计数。
2. 仅性能异常时允许原图处理在途。若完整性存疑，暂停新的 resume 和有风险的派发，保留本人只读查询、可安全取消和保存对账。受影响等待期限按已批准的停机补偿规则处理，页面告知。禁止清 Redis、删除检查点、绕过版本校验或直接重发模型。
3. 按状态核对 QUEUED、RUNNING、两种 WAITING、SAVING、RECONCILING、未投递事件和旧 v2 占用。保留能读原图的 Python、Java、前端待办页和中间库。恢复匹配制品后按原操作接续或由用户明确取消。已完成的行程不重写，不自动转成其他工作流。
4. 任务排空并走完恢复窗口后再撤新路由。验证旧版对新增正式历史的读取、编辑和聊天限制。若旧版只能读，保留兼容读写补丁，不能直接退到缺少能力判断的提交。保留增量表直至备份、保留期和回读验证完成。技术回退与清理分开。
5. 重跑普通规划、历史查询、旧版本隔离、报价确认和 SSE 续传，核对每笔已受理决定去向。记录停用前后数量、残留项和恢复耗时，修复并重放原故障后才考虑重新开放。

## 10. 后续路线和业务决策

### 10.1 按证据扩展，逐个场景放行

| 顺序 | 新增能力与可复用入口 | 独立验收及保留现状的条件 |
| --- | --- | --- |
| P8.1 自然语言复杂行程 | 从 `F/utils/tripBrief.ts` 的明确字段预填出发，Python 给出结构化草稿、原文依据和歧义。Java 校验日期、城市、人数、房数、预算单位、约束，用户核对再提交 | 用「四人带长者，人均两千，下周末去杭州，必须去西湖，尽量连住」测试人均与总额、相对日期和冲突。缺信息不猜，未确认不启动。跨城、多段住宿未建模时明确提示并保留表单 |
| P8.2 多轮澄清 | 复用交互号和基版，按轮只问影响可行性的缺项。用户纠正人数后使旧住宿与费用失效，已有明确字段不重复询问。建议最多两轮后回表单 | 断线、跨天、旧答晚到、重复答复、拒答和切账号均可复现。若接聊天，同时测 `Guide.vue` 与 `SmartAssistant.vue`，不把任意聊天文本解析为确认 |
| P8.3 天气变化局部重规划 | 保留原「刷新天气」只更新当前页。Java 取有来源和时刻的预报，用户发起调整，图只生成受影响日差异。复用 `ForecastService`、`TripAdjustments`、`proposal.py` 和正式提案确认、拒绝、撤销。无聊天消息的入口另定提案来源 | 第二天下雨只换上午室外非锁定点，重算受影响路程和费用。锁定项、其他日和订单不动。无预报、已改版、重复确认和撤销有测试。现有单轮提案已满足时保留它 |
| P8.4 质量评估与有限修正 | 先只读打分，再试单项修正。Java 判定硬约束，Python 按时间冲突、重复、预算、天气适配和偏好逐项解释。已有每日 repairs、用户预算修订和图质量修正共享总耗时及调用上限，分别统计 | 固定正反例与盲评，同输入比较无修正和最多一次局部修正。越界、质量无提升、方案重复或达到上限立即退出，交回用户。硬约束不合格不得保存，模型自评分不能代替业务复核 |

若需求仍是单次选点、确定性核价、简单问答或现有雨天提案即可覆盖，继续使用现有实现。只有暂停、分支与恢复收益经验证才扩图。**第三阶段**再清点模型供应商、知识源、文档和工具适配的实际重复代码。只挑一个重复点比较 LangChain 组件的接口、依赖、延迟、成本和可替换性。LangGraph 可能带来传递依赖，不据此改写 SDK、正式检索、聊天或工具体系。

### 10.2 业务与运维待定清单

已确认使用 LangGraph。P5a 已将等待期间变价后强制重确认作为默认关闭的本地试点规则。P3、P4 旧修订遗留的 `CONFIRM_REQUIRED` 仍须隔离对账，不自动转成新中断。正式等待期限、停机补偿、保留与清理仍待确认。

**P7 后续门槛。** [隔离验收](LANGGRAPH_P7_ACCEPTANCE.md)仅验证本地故障恢复与回退。按第 9 节，真实测试账号、模型预算、正式运维与产品决策需要单独授权和证据。普通入口和交互开关保持现状。没有新的授权不得启动 P8。

| 最晚决策点 | 需要确认 | 本文用于写测试的建议 |
| --- | --- | --- |
| P0 后、P2 前 | 什么算用户给了预算，零元、默认值、人均、费用范围和缺价如何解释 | 显式确认同行总额才参加。零元确认为零上限。展示范围和缺项，不承诺全程成交价 |
| P2 前 | 「第一版」取自动换房前还是后，两个方向能改多少，只有一个方向怎么办 | 取换房前。A 仅住宿，B 仅可替换景点，少于两项如实展示并给人工出口 |
| P2 前 | 达标是否直接保存，超限、无解和缺价可否接受，是否保留未采用草稿 | 初稿及有效用户修订达标且费用齐全按事前提示保存。核价刷新除外。修订最多两次，超支和缺价明确接受才存。无合法路线不允许强存。只将最终结果写正式历史 |
| P3 前 | 等待时能否并行创建，期限、停机补偿、过出发日、价格变化和数据保留 | 一人一笔，24h 一轮、总等待 72h，超过出发日期不继续，变价重确认，终态后按批准期限清理 |
| P1b 评审与 P7 前 | 是否接受新增持久库，谁负责备份、迁移、容量和故障对账，真实模型预算及灰度阈值 | 没有持久化恢复演练、明确责任人或成本证据时维持离线试点。实际供应商验证和放量单独授权 |

**交付判断**　[P7](LANGGRAPH_P7_ACCEPTANCE.md) 在 [P5b](LANGGRAPH_P5B_ACCEPTANCE.md) 和 [P6](LANGGRAPH_P6_ACCEPTANCE.md) 的单实例闭环上完成本地双实例接管、增量升级与备份回退。真实登录流程仅用合成账号，模型为模拟响应。未验证正式环境运维、容量、真实成本或业务净收益。继续保留普通 v2，P8、真实环境验证和扩大试点均未放行。
