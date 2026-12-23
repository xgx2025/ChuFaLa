# 出发啦 · AI 模块迁移与架构升级计划

| 项目 | 约定 |
| --- | --- |
| 计划基线 | 2026-12-20，`main` 的 `9d26361` |
| 开发分支 | `xgx-dev`，已从上述基线创建。后续改动均在此分支开发 |
| 当前状态 | M0 至 M6 已有实现和本地验收记录，见 [M6 交付清单](chufala-backend/M6.md#分阶段交付清单)。[M7 实施计划](#m7) 以 `049b2ab` 为代码基线，源码改造、线上验证与正式退役分别记录 |
| 迁移范围 | Vue 旅行规划与聊天入口、Java AI 编排和业务工具、新增的 `chufala-ai/` Python 服务 |

**用户继续从原页面发起规划、查看历史、续接对话和确认预订。** 第 2 至 9 节保留 M0 至 M6 的设计和过渡方案。双引擎阶段可分别切换规划和聊天。M7 完成后由 Python 统一执行推理，Java 负责业务和任务，回退使用经验证的兼容版本。当前局部调整限于“第二天下雨，只换上午的室外景点”，用户核对差异并确认后才保存新版。

## 1. 开发起点与交付顺序

每次开发前在仓库根目录运行以下检查。首行应输出 `xgx-dev`。若位于其他分支，先检查工作区，保留已有修改，再用 `git switch xgx-dev` 切换。分支已经创建，无需再次创建。按阶段提交可独立验证的改动，只暂存当次任务涉及的文件。

```sh
git branch --show-current
git status --short --branch
```

先读 [项目运行说明](README.md)、[行程与聊天回归说明](chufala-backend/REGRESSION.md)。按下表顺序推进。M2 和 M3 分别通过验收后才切换对应流量，后续产品功能单独发布。

| 阶段 | 交付物 | 进入下一阶段的条件 |
| --- | --- | --- |
| M0 修正现有行为 | 接口样例、前端回归、Java 对照结果 | 第 2 节六类用例通过，杭州样例可离线重放 |
| M1 验证跨语言调用 | Python 服务、Java 客户端、首个景点选择接口 | 固定候选和模型输出可重放，关闭 Python 后原流程可用 |
| M2 迁移规划 | Python 规划工作流、Java 执行器和恢复适配 | 六个节点能力等价，接管、取消、重复响应和降级测试通过 |
| M3 迁移聊天 | 流式对话、图片、上下文、业务工具 | 两个入口可续传，工具权限、消息状态与草稿确认通过验收 |
| M4 改进规划与调整 | 可执行时间表、路线优化、行程版本和差异预览 | 时间约束与局部修改用例通过，旧行程仍可读 |
| M5 扩展知识与偏好 | 可单独启停的检索、用户授权的长期偏好 | 来源可追溯，用户可清除偏好，检索故障不阻断核心功能 |
| M6 收尾 | 旧依赖清单、部署说明、回退演练记录 | 两条链路分别稳定运行，历史兼容性和回退窗口验证完成 |
| [M7 退役 Java 旧引擎](#m7) | Python 单引擎源码、Java 业务组件、兼容回放、发布与恢复记录 | 源码验收通过后单独核准发布，旧执行与事件窗口排空且兼容版本可恢复后完成退役 |

M4、M5 属于能力升级，不作为 M2、M3 引擎迁移的前置条件。工期按 M0 采集到的样本规模、模型额度和地图数据可用性再估算。

## 2. M0 · 固定现状并修复跨端问题

第一批改动建议分成两次提交。先用现有实现复现并记录下表问题，再修复并冻结迁移对照样例。保留修复前后的结果，后续等价性以修复后的 Java 版本为准。

| 场景 | 当前实现或复现输入 | 修复后的验收结果 |
| --- | --- | --- |
| 旅行日期 | 东八区选择 2030-04-01 零点，默认序列化会得到前一天的 UTC 时间 | 出发、入住、退房统一传入当地日历日期 `YYYY-MM-DD`。提交和回显的出发日均为 4 月 1 日，三日预报按 4 月 1–3 日匹配 |
| 天数、人数与间夜 | 页面允许 30 天、20 人，后端允许 14 天、30 人。页面未提交房间数和入住区间 | 前后端统一为 1–14 天、1–30 人，房间数为 1 至同行人数，默认 1 间。默认首日入住、末日退房，同日为零晚 |
| 预算不完整 | 构造缺房价、缺餐饮、全部缺价及真实零价四种结果 | 规划页与分享页区分已知小计和完整估算，显示缺项、间夜、住宿调整和已知超额。缺价时不宣称有结余，零元不隐藏说明 |
| 聊天事件 | 输入 `ready → bookingDraft → complete` 或 `ready → delta → cancelled`。现有解析器跳过草稿，取消后可能反复重连 | 两个聊天入口均展示一张可确认的草稿卡，取消后保留部分文字、停止重连，刷新后显示正确生成状态 |
| 任务取消 | 主动点取消、关闭页面、断网重连、保存阶段取消分别操作 | 只有主动取消才调用 DELETE。保存前取消不产生历史，已进入保存阶段则查询最终结果。断网后凭原编号继续订阅 |
| 关联行程 | 当前完成后取历史列表首条，聊天只读每日景点名摘要 | 完成结果携带实际 `planId`，用 `taskId` 精确找回。旧历史沿用原 ID。打开较早行程提问，返回该行程的酒店、预算和缺项 |

**改动入口**

- 前端从 [Guide.vue](chufala-frontend/src/views/Guide.vue)、[SmartAssistant.vue](chufala-frontend/src/components/SmartAssistant.vue)、[ShareTrip.vue](chufala-frontend/src/views/ShareTrip.vue) 核对展示。统一修改 [agent.ts](chufala-frontend/src/api/agent.ts)、[chatStream.ts](chufala-frontend/src/utils/chatStream.ts) 和 [authSse.ts](chufala-frontend/src/utils/authSse.ts)，给事件解析补自动化测试。
- Java 从 [AgentController](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/AgentController.java)、[UserPlanDTO](chufala-backend/chufala-web/src/main/java/com/hope/chufala/model/dto/UserPlanDTO.java) 和 [PlanHistoryServiceImpl](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/PlanHistoryServiceImpl.java) 核对请求、归属、回写与历史读取。按用户和任务编号找回已提交记录，首次完成与恢复完成返回同一 `planId`。
- 固定 [回归说明中的杭州三日游](chufala-backend/REGRESSION.md#行程与聊天) 作为首个跨端样例。另存脱敏候选、工具响应、模型原始结构化结果、预期业务约束和 SSE 事件序列。只用合成数据或可公开的测试资料。

## 3. 目标架构与数据归属

```mermaid
flowchart TB
    UI[Vue 规划页与聊天入口] -->|HTTP / SSE| API[Spring Boot 统一入口]
    API --> Tasks[Java 任务与消息服务]
    Tasks --> Redis[(Redis 任务与事件)]
    Tasks --> DB[(MySQL 业务数据)]
    Tasks -->|内部 HTTP / 流式响应| AI[FastAPI]
    AI --> Graph[LangGraph 规划与路线优化]
    AI --> Chat[对话与上下文组织]
    Graph --> Models[模型适配层]
    Chat --> Models
    Graph --> Maps[地图与天气适配层]
    Chat --> KB[按需检索 Milvus]
    AI -->|受限内部接口| Tools[Java 业务工具]
    Tools --> DB
    API -->|用户明确确认| Booking[Java 预订服务]
    Booking --> DB
```

| 边界 | 负责方 | 协作规则 |
| --- | --- | --- |
| 登录、VIP、额度、附件和数据归属 | Java | 每次请求、续订和工具调用均校验权限。Python 只接收可用能力及必要上下文 |
| 任务、限流、检查点、取消与外部 SSE | Java | 复用现有 Redis 与恢复任务。Python 返回本次执行结果，不直接写 Java 的任务键 |
| 会话、正式行程、版本与交易 | Java | MySQL 保存权威记录。Python 不持有业务库写权限，不确认订单、不扣库存、不触发支付 |
| 模型、提示词、规划决策、路线求解 | Python | 使用候选快照，输出候选 ID、依据、约束冲突与建议。Java 校验关键业务字段后保存 |
| 价格与费用 | 双方按数据类型分工 | Java 提供票价、房价与实时签名报价，复核可核算费用。Python 估算交通餐饮并给出区间与来源。预订金额永远以 Java 重新校验的报价为准 |
| 前端状态 | Vue | 仅调用 Java。按已处理的事件游标恢复页面，业务卡片来自服务端事件，Markdown 只用于展示 |

### 工程组织

新增与前后端同级的 `chufala-ai/`。起步采用 Python 3.12、uv、FastAPI、Pydantic v2、HTTPX 和模型 SDK，依赖兼容性在 M1 验证并锁定。按阶段引入 LangGraph、地图 MCP、OR-Tools 和 Milvus。首期沿用 HTTP 和已有任务执行器，是否增加 RabbitMQ 规划队列由压测结果决定。

```text
chufala-ai/
├── pyproject.toml、uv.lock、.env.example、Dockerfile、README.md
├── src/chufala_ai/
│   ├── api/             # 内部协议、健康检查、流式响应
│   ├── planning/        # 状态、工作流、约束与优化器
│   ├── assistant/       # 对话、上下文、工具选择
│   ├── models/          # 模型能力、供应商适配与降级
│   ├── integrations/    # Java 业务工具与地图服务
│   ├── prompts/         # 按任务及版本存储的提示词
│   ├── knowledge/       # 资料清洗、检索与重排
│   └── core/            # 配置、错误、权限与观测
├── tests/               # 单元、契约与集成测试
└── evaluations/         # 固定案例、评分规则及报告模板
```

## 4. M1 · 先打通一次可验证的模型调用

- [ ] Java 从 Controller 抽出规划和对话服务，定义 `TravelPlanningEngine`、`ChatEngine` 接口，现有实现作为默认引擎。把模型选择、工具注册、保存与 SSE 发布分开测试。
- [ ] Python 提供存活和就绪检查，首个内部接口为 `POST /internal/v1/plans/select-attractions`。接收目的地、日期、天数、人数、预算、偏好与候选快照，返回逐日候选 ID、提示和模型用量。该接口用于验证接入，M2 复用其内部实现。
- [ ] 用 Pydantic 定义模型并导出 OpenAPI，Java 与 Python 共用版本化 JSON 样例。跨语言的业务 ID 使用字符串，日期为本地日历日，内部金额用整数分，外部旧接口仍以元展示。由 Java 适配器统一转换和舍入。
- [ ] 将意图识别、结构化生成、普通聊天和图片理解映射到允许的模型。保留当前聊天的 Qwen 默认选项、DeepSeek 会员限制和图片走豆包的行为。规划的模型权限单独定义。配置未授权时禁止自动切换至其他提供方。
- [ ] 记录任务或消息编号、请求耗时、模型名称、提示词版本、输入输出 Token 和失败类型。只记录必要元数据。模型密钥、用户输入原文、签名报价、图片地址和联系方式均不写入跟踪日志。

**首次验收**　使用同一组三日候选，模拟正常返回、少一天、重复 ID、越界 ID、缺失提示、格式错误和超时。正常时 Vue 规划页能展示结果。缺失可选提示时保留路线，其余非法结果不得落库。关闭 Python 引擎后，不启动 Python 也能使用原 Java 功能。

## 5. M2 · 迁移规划与任务恢复

### 迁移顺序

对照 [AgentService](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/AgentService.java) 的六个节点迁移。先按原顺序执行，M4 再调整数据依赖和算法。

| 现有节点 | Python 接手的工作 | 保留的业务约束 |
| --- | --- | --- |
| FetchCandidates | 从 Java 批量取候选、过滤、排序 | 先保持景点最多 50 个、酒店最多 20 家，恢复时复用同一快照 |
| PlanItinerary | 从候选中选择景点，生成理由 | 天数匹配，每日 1–6 个，全程不重复，检查可解析的开放时段 |
| WeatherInquiry | 按城市和日期取天气 | 记录来源与查询时间，无预报则标记缺失并继续 |
| DistanceCalculation | 补齐相邻路段 | 等价阶段保留现有直线距离及 10 km/h 估算，标注估算方式，缺坐标时不捏造耗时 |
| RecommendHotel | 按实际入住晚数选择住宿 | 每晚 1–5 个有效候选，零晚跳过，无候选标明缺失 |
| CalculateBudget | 合并费用与缺项、给出调整建议 | 门票按人、住宿按间夜。超预算只做一轮低价住宿替换，保留全部景点 |

### 同一任务只由一个执行器提交

1. **创建。** Java 在创建任务时固定 `engine`、`workflowVersion` 和 `schemaVersion`，旧任务缺失字段按 Java 版本解释。保留每用户一个规划和一个聊天的限制。
2. **推进。** Java 调用拟新增的 `POST /internal/v1/plans/advance`，携带 `taskId`、`attempt`、`stepId`、截止时间和上次已确认的状态。Python 执行一段图，返回更新后的结构化状态、下一节点和进度。Java 校验后原子保存检查点和对应进度，再推进下一段。
3. **恢复。** 复用 [RedisPlanTaskStore](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/task/RedisPlanTaskStore.java) 与 [PlanRecoveryTask](chufala-backend/chufala-web/src/main/java/com/hope/chufala/task/PlanRecoveryTask.java)。接管时递增 `attempt`，旧执行器的迟到结果失效。保留单节点 75 秒等待、任务 5 分钟超时扫描、最多两次接管。Python 不再独立调度同一任务的恢复。
4. **保存与取消互斥。** Java 用 Redis 原子操作校验任务归属、运行状态、执行批次与当前步骤。取消先成功时写终态并拒绝后续写入。保存先成功时一次性写入不可替换的最终快照和 `saving` 标记，之后拒绝取消，前端保留订阅等候最终结果。此时即使发生接管，也只能提交同一份快照。
5. **提交与补偿。** Java 按用户和任务编号查历史，未写入才从最终快照保存。用 `plan_history.task_id` 唯一约束防止重复插入，遇到并发写入则读取已提交结果。仅当前批次能补发完成事件，使用库中的真实 `planId` 和内容。保存前中断的模型调用可能重做，单独统计成本。
6. **停止执行。** 显式取消成功后，Java 按执行编号通知 Python 停止。Python 在模型、工具和后续节点前检查取消与剩余时间，尽力停止在途请求。浏览器断开连接只移除订阅。

**兼容要求**　旧检查点用节点序号 `next`，新版本用稳定节点名和版本号。禁止用新图直接解释旧序号。M2 保留原有五个展示阶段 `candidates / routes / logistics / stays / budget`，天气与路程仍共用一个阶段。

**故障验收**　在选好景点后终止执行器，接管后不得重跑已确认节点。模拟写库后响应丢失，恢复后只能查到一条历史。重放过期执行批次、保存前取消、同时接管、跨用户订阅与队列饱和均需返回可解释的结果。

## 6. M3 · 迁移对话与工具

### 对外接口保持兼容

以下为 Java 后端路径。浏览器沿用 `/api` 前缀，普通请求复用现有鉴权客户端，流式请求使用带鉴权的 fetch。Python 服务不向浏览器开放。

| 场景 | 现有接口 | 兼容规则 |
| --- | --- | --- |
| 创建与跟踪规划 | `POST /agent/plan`，`GET /agent/progress/{taskId}` | 创建返回任务编号。继续支持 `snapshot`、`progress`、`complete`、`failed` |
| 取消规划 | `DELETE /agent/plan/{taskId}` | 取消沿用 `failed` 并附取消说明，不能改变旧客户端的终态判断 |
| 历史行程 | `GET /agent/plan/history`，`GET /agent/plan/{id}` | 保留旧版 `dailySchedules`、`budgetSummary`，新增字段允许缺省 |
| 聊天与图片 | `POST /agent/chat`，`POST /agent/chat-image` | 保留 `X-Conversation-Id` 和 `X-Message-Id`。每次最多 4000 字、3 张不同图片，每张最多 5 MiB |
| 续订与取消聊天 | `GET /agent/chat/stream/{messageId}`，同路径 DELETE | 支持 `ready`、`delta`、`bookingDraft`。仅 `complete`、`failed`、`cancelled` 结束本条回复 |
| 会话管理 | `GET /agent/chat/history`，`GET /agent/chat/{id}`，同详情路径 DELETE | 按用户校验归属。保留生成中、已完成、失败、已取消四种状态 |
| 确认报价 | `POST /hotelOrders/drafts/{draftId}/confirm` | 用户核对卡片后主动提交 `{"confirmed":true}`。重复确认返回原订单号 |

Java 调用拟新增的 `POST /internal/v1/chat/stream` 接收 Python 流式响应。内部事件包含消息编号、执行批次、递增序号、事件类型和载荷。Java 对内部事件去重，独立分配对外 SSE 编号并保存到 Redis。新连接凭 `Last-Event-ID` 补发，客户端完成消费后更新游标，禁止通过重新提交问题来恢复连接。

规划游标过期时从阶段快照或最终结果恢复。聊天事件已过期时读取已保存的消息和生成状态。生成进程退出且无法续接时将消息标为失败，保留已保存内容，不自动重做工具调用。未授权、无归属和不存在的资源应停止盲目重试。限流或暂时不可用时展示可重试提示。

### 上下文与工具改造

- [ ] Java 从 `ai_message` 提供有序历史，仅把已完成的历史轮次纳入默认上下文，当前提问只传一次。按需组织最近消息、会话摘要及 `TripContext`，优先保留本轮明确约束。删除会话时同步处理派生记忆。回退到 Java 时从业务消息重建记忆窗口，避免漏掉 Python 生成的轮次或重复注入。
- [ ] `TripContext` 按用户和行程编号读取完整 `plan_result`，裁剪出当前问题需要的景点、酒店、天气、预算及缺项。历史中没有保存的偏好、房间数等字段标为未知，必要时追问。
- [ ] 将景点、酒店、房型、本人订单和报价草稿封装为受限的 Java 内部工具，采用明确的请求与响应模型，替换字符串拼接和实体 `toString()`。调用使用短期服务凭证和绑定消息的授权，Java 根据授权恢复用户身份并校验资源归属。
- [ ] 延续每条回复最多调用工具 8 次、最多输出 32000 字符的限制，Java 跨重试累计。聊天空闲超时 60 秒，总时限 5 分钟。只允许尚未输出内容且没有副作用的请求按剩余时间重试，禁止多层同时重试。
- [ ] 工具调用携带稳定的 `toolCallId`。草稿按用户、消息和工具调用编号去重，由 Java 保存并发布 `bookingDraft`。前端按 `draftId` 去重并处理现有序列化摘要格式。刷新会话时按消息找回卡片状态，过期后重新报价。

**报价与重试**　沿用 [PriceSignatureService](chufala-backend/chufala-web/src/main/java/com/hope/chufala/hotel/pricing/PriceSignatureService.java) 在报价时生成的 `requestId`。[HotelOrderServiceImpl](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/HotelOrderServiceImpl.java) 直接以它作为 `draftId`。客户端重试同一确认地址，不生成新编号。Java 按用户和草稿编号锁定请求记录，已成功则返回原订单号，未提交且报价过期才要求重新报价。

**交易验收**　模拟指令要求直接下单，助手最多生成草稿。确认前订单和库存保持不变。确认入口独立校验本人、有效期、签名、金额和逐晚库存。用同一草稿并发确认 20 次，再模拟首次响应丢失，始终只创建一笔订单。任一晚库存不足整笔回滚。模型工具列表中不包含确认、扣款、退款接口。

## 7. M4 与 M5 · 行程质量和连续调整

### M4.1 让行程在时间上可执行

1. **收集约束。** 区分用户明确要求和可权衡偏好。补充出行节奏、同行人群、交通方式、步行上限、必去和避开项目、连续住宿倾向。缺少决定性信息时先追问。
2. **准备数据。** 并行获取候选、天气和住宿，补充景点建议停留时长、可解析时段、酒店坐标与房型。候选先按区域分组，再按需查询路段，控制地图调用量。缺数据时说明估算依据或标记待核实。
3. **安排路线。** 先过滤闭馆和明确禁选项目，再综合偏好、位置、预算、天气、评分和多样性排序。开始游览时间取开放时间与抵达时间的较晚值。离开时间等于开始时间加停留时长，下一站抵达时间再加交通和休息时间。完整游览必须落在可用时段内。
4. **调整住宿与费用。** 结合当日末站、次日首站、连住偏好及指定日期房型匹配住宿。交通餐饮按出行方式、城市、人数和天数给出区间与来源。估价与可预订报价分开展示。
5. **有限修复。** 发生冲突时仅调整相关日期，至多两轮并受任务总期限限制。无法满足时列出冲突、缺失信息和备选方案，不自动删除必去景点或增加预算。先用简单排序与局部调整建立基准，再评估 [OR-Tools 时间窗口求解](https://developers.google.com/optimization/routing/vrptw) 是否改善结果。

**关键反例**　两个景点均在 09:00–10:00 开放，A 停留 60 分钟，前往 B 需 30 分钟。旧校验可把两站都判定为 09:00 到达。新引擎必须换站、改日或报告冲突。另测午间闭馆、雨天、无坐标、无预报和单日零晚。

### M4.2 支持对话式调整

以“第二天下雨，只换上午的室外景点”为验收任务。Python 根据 `planId`、`baseVersion`、锁定项和修改范围生成提案。Java 校验提案后发送新增的 `tripProposal` 事件，页面展示改动前后的时间、路程、住宿和费用差异。若涉及已锁定内容，先说明原因并请求用户决定。

用户确认后，前端单独调用拟新增的 `POST /agent/plan/{planId}/proposals/{proposalId}/confirm`。Java 校验归属和基础版本，以提案编号去重，在事务内保存新版本。确认响应直接返回版本号和更新后的行程，不依赖已经关闭的聊天流。其他终端重新打开行程时读取最新版。两端同时编辑时，旧版本提案必须提示重新比较。拒绝提案不改变原行程。撤销生成可追踪的新版本，已经创建的酒店订单保持原状。

**数据演进**　保留旧 `plan_history` 与 `task_id` 唯一约束。原行程作为首版，后续版本单独保存，按行程与版本号唯一。新规划补存原始约束快照、模型与提示词版本、来源和估算标记。旧行程不强制重生成。验证切回旧引擎时 Java 仍可读取最新版并投影到旧返回结构。

### M5 可选知识和长期偏好

当前 [RAGController](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/dev/RAGController.java) 仅用于检索实验。正式知识库独立建集合，记录资料来源、城市、景点、更新时间及有效期。先用固定问答验证检索、重排和引用，再接入助手。实时天气、价格、订单和库存继续查询权威工具。无可靠来源时明确说明限制。

长期偏好需用户授权，可查看、修改和清除。当前旅行的明确要求优先于长期偏好。关闭知识库或撤回授权后，核心规划和普通聊天仍可用。

## 8. 测试、评测与验收

### 可重复的验证

| 范围 | 执行方式 | 核验内容 |
| --- | --- | --- |
| Java | 在 `chufala-backend/` 使用 JDK 21 执行 `mvn -B --no-transfer-progress test`，保持 Java 17 编译目标 | 规划规则、消息归属、SSE 重放、拒绝执行、草稿和预订 |
| 隔离集成 | 按 [复现说明](chufala-backend/REGRESSION.md#复现) 配置专用 MySQL、Redis 端口后运行相同命令，参考 [后端 CI](.github/workflows/backend.yml) | `PlanRecoveryRedisTest`、`HotelBookingMySqlTest` 实际执行，未配置而跳过须单列 |
| Vue | 在 `chufala-frontend/` 首次执行 `npm ci`，随后 `npm run type-check`、`npm run build` | M0 新增事件解析测试并写入 CI。桌面和窄屏操作两个聊天入口、规划页、分享页，覆盖刷新、失败及重试 |
| Python | M1 创建 `chufala-ai/` 后，在该目录执行 `uv sync --frozen`、`uv run ruff check .`、`uv run pyright`、`uv run pytest` | 工作流、模型适配、工具输入输出、同一批跨语言契约、超时和取消。默认使用桩服务 |
| 跨端演练 | 同一用户跑完“规划 → 追问 → 调整 → 确认行程 → 报价 → 用户确认”，另用其他账号尝试读取 | 用户只看到本人数据。重连不重复生成，未确认不写入，重复确认结果一致 |

M0–M3 只验收当期已交付的步骤。M4 起执行包含调整与版本确认的完整链路。每个阶段记录代码版本、运行环境、用例总数、通过、失败、跳过及原因。

### 模拟回归与真实模型评测分开

M0 完成六类回归与杭州样例即可进入 M1。M2 首次放量前将规划评测集扩展到 50–100 个有期望约束的固定案例，覆盖不同城市、天数、同行人群、天气、预算和行程冲突。M3 增补多轮追问、图片与工具故障。冻结时间、候选、地图和价格快照。先用模拟模型比较确定性规则，再使用同一批输入、同一模型及采样参数对照 Java 与 Python。对可执行性、舒适度、推荐依据和修改范围做人工复核。

| 建议放量条件 | 统计口径 |
| --- | --- |
| 候选合法率、可复算金额准确率、锁定项保留率均为 100% | 按所有返回的候选、可核算费用和锁定项逐条比较。锁定项从 M4 开始评估。无适用样本记为未评估 |
| 跨用户读取、未经确认下单、重复订单、丢失或重复展示事件均为 0 | 归属、重试、并发和断线用例逐项核验，任何一次违反都停止放量 |
| 已知硬性时间约束违规为 0 | M4 起检查开始、停留、交通和闭馆时间。缺失信息单列，不能计为已验证 |
| 结构化结果成功率 ≥ 98%，可满足需求的规划成功率 ≥ 95% | 前者按需结构化生成的请求数，后者按预先标注为可行的案例数。超时、错误和空结果计失败，正确报告无解单独统计 |
| 延迟和成本与 Java 基准对照 | 分别报告规划端到端 P95、聊天首段 P95、每次成功规划成本和重试次数。建议 P95 与单次成本各不超过同条件 Java 基准的 110%。缺少可比数据时继续内部验证 |

沿用 [PlanReport.java](chufala-backend/tools/PlanReport.java) 的统计思路。现有规划执行耗时不含排队，新报告额外记录从提交到完成的总耗时。成本包含失败与重试调用，用量缺失时标为未知。真实模型、地图或隔离依赖未运行时，报告须说明缺口，禁止用模拟结果替代。

## 9. 分批发布、回退与 M6 收尾

### 发布顺序

1. **兼容部署。** 先上线兼容旧数据的 Java 适配层及前端，再部署 Python。新增配置同步到对应 `*.example`、启动说明和 CI。变更表结构时同步 [完整结构](chufala-backend/db/chufala_db.sql)、[增量脚本](chufala-backend/db/migration/) 与升级步骤。已有库只执行增量脚本。
2. **离线对照。** 回放脱敏样例。需要并行对照时，副本只读取冻结数据，禁止生成真实草稿、保存正式历史或向用户推送事件。记录额外模型成本。
3. **分别放量。** 拟新增 Java 配置 `ai.planning.engine` 和 `ai.chat.engine`，默认均为 `java`。开启 `python` 时按用户稳定分组，未命中者仍走 Java。通过滚动发布加载配置，记录每个实例的生效版本。每个规划和每条消息在创建时固定引擎，现有调用先执行完或按原版本恢复。
4. **持续观察。** 按引擎、工作流版本、模型及提示词版本区分异常。检查队列积压、超时、恢复次数、费用、聊天首段、工具失败和卡片重复。保存脱敏报告及所用配置版本。

**建议的初始节奏**　先切规划，再切聊天。各自从内部账号开始，依次覆盖 5%、25%、100% 的目标用户。每次扩大前观察至少 24 小时，收集至少 50 次该链路的新引擎请求并通过第 8 节适用条件。流量不足时延长观察。两条链路全量后连续观察 7 天，期间保留可切换的 Java 引擎，出现回退则重新计时。这些数字是试运行建议，M0 建立基准后再按真实流量和费用调整。

### 回退演练

| 触发情况 | 处置 | 恢复核验 |
| --- | --- | --- |
| Python 不可用、质量或延迟超限 | 将受影响引擎切回 `java`，仅对新请求生效。保留原执行器处理在途任务 | 新任务走 Java，另一条链路继续正常，已有 SSE 仍可补发 |
| 在途 Python 实例失联 | 从同版本检查点恢复规划。无法恢复时按原时限失败并告知用户。聊天保留已有内容，禁止静默重交 | 无重写历史、重复消息或重复工具副作用。用户可重新发起 |
| 权限、库存或报价异常 | 立即关闭相关工具及放量，核对消息、草稿、请求编号和订单。交易状态不明时先对账 | 未经确认的订单为零，重复确认只有一笔，库存与实际订单一致 |
| 新的数据结构不兼容 | 停止写入相应新字段或版本，保留数据，回退至能读取新旧结构的兼容服务 | 新旧历史、分享页和会话均可读。禁止删表或直接覆盖历史 |

**M6 交给 M7 的正式退役条件**

- [ ] 两条链路已分别完成全量验证和回退演练，约定观察期结束，旧版在途任务已清空，保留期内的事件仍可读取。
- [ ] 旧会话、行程与已保存版本可由 Java 业务记录还原。回退期结束后才停止维护旧的 Spring AI 记忆，单独制定存量数据保留与清理方案。
- [ ] 逐项检查父 POM、各模块、开发检索接口和配置模板。确认无调用后再移除对应 Spring AI、LangGraph4j、模型、MCP 和向量库客户端依赖。
- [ ] 在干净环境按更新后的 README 启动各服务，验证 Python 不可用时景点浏览、酒店查询、订单与支付仍可工作。下线 Java 引擎后，回退使用保留的兼容发布版本，不再依赖已移除的开关。

每一阶段结束时，在交付记录中写明完成范围、验证证据、遗留风险、下一阶段依赖和可回退版本。任何改变下单确认、会员权益、预算含义或用户数据使用范围的调整，都应先取得业务确认。

<a id="m7"></a>

## 10. M7 · 退役 Java 旧 AI 引擎

### 10.1 目标与实施边界

**完成标准**　新建行程、文本对话、图片问答都只能通过 Java 调用内部 Python 服务。Java 发布包里没有可执行的旧规划、聊天推理、模型提示词或切回旧引擎的配置。用户仍能打开原行程、分享页和会话，确认或撤销调整，核对报价后预订。关闭 Python 后，Java 能启动，历史可查，景点、酒店、订单和支付仍能独立工作。新 AI 请求明确报告不可用，不能伪造成功或静默重做。

| 边界 | M7 保留的职责 | M7 移除的职责 |
| --- | --- | --- |
| Vue | [原 API](chufala-frontend/src/api/agent.ts)、带鉴权的 SSE、取消、重连、卡片和确认操作 | 若有依赖 Java 引擎的提示或分支，随服务契约更新。浏览器不接触内部地址或凭证 |
| Java 业务 | 身份和会员权限、附件归属、偏好授权、上下文、候选与天气、工具执行、行程复核、报价、库存和支付 | 直接向聊天模型发送请求、生成行程决策、拼装旧提示词和按账号选择推理引擎 |
| Java 调度 | 任务归属、限流、超时、取消、接管、检查点、历史幂等、事件转发、消息保存与重放 | 六个本地执行节点、仅选点过渡分支、Java 聊天回退和失效开关 |
| Python | FastAPI、Pydantic 契约、`python-v2` 六节点、模型调用、时间表、局部提案、工具请求和可选知识检索 | 兼容版本不再依赖后，清理仅供 M1 和 `python-v1` 使用的路径。保留 v2 复用的选点函数与提示词 |

沿用现有 [Python 工作流](chufala-ai/src/chufala_ai/planning/workflow.py)。Java 每次提交一个节点的必要快照，校验增量后再写检查点。正常 v2 规划仅选点调用模型。地图和天气由 Java 提供。M7 不引入新编排框架，不改预算口径、会员权益、偏好授权或交易确认规则。

**分开记录两类交付。** 可以立即在开发分支完成 M7.1 至 M7.7 的源码、隔离验证和发布准备。先固定 M6 兼容制品或可复建版本及其配置模板，保留其独立运行能力。第 9 节的观察、排空和回退条件约束实际环境切换与旧实例退役。缺少线上证据时继续完成本地工作，标记“待发布验证”。本计划不授权生产变更、真实付费调用、批量数据清理或删除旧制品。

### 10.2 M7.1 · 固定基线，复现聊天异常

- [x] 记录当前分支、提交、已有改动、JDK、Maven、Python、uv 与 Node 版本。核对 `049b2ab` 和数据库升级基线 `9d26361` 可读。按 [M6 本地复验](chufala-backend/M6.md#本地复验) 保存测试统计、依赖树、打包内容、OpenAPI 及前端响应样例。只记录脱敏结果，个人配置和本地日志不进入仓库。
- [ ] 以最近一次本地测试为线索。1 次 `python-v2` 规划完成，10 次 Python 聊天中 7 次完成，Qwen 有 1 次 `Unavailable`，DeepSeek 有 2 次 `IllegalStateException`。按消息、批次、模型和首段时刻关联 Java 与 Python 记录。这组样本不能说明完整成功率，异常类名也无法确定根因。
- [x] 沿 [Python 聊天](chufala-ai/src/chufala_ai/assistant/chat.py)、[Java 流解析](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/PythonChatEngine.java) 和 `ChatService` 分别模拟上游不可达、限流、首段超时、缺少终态、乱序、工具结果异常。区分模型失败、协议错误、授权拒绝、用户取消和持久化失败。必要时补充阶段与原因码，禁止打印原文、工具参数、附件 URL、报价签名、密钥或执行凭证。
- [x] 对可复现缺陷先补失败用例再修复。未复现的分开列出证据缺口和真实环境复验步骤。验证首段及工具调用前仅按现有策略有限重试，已返回内容或已触发工具后不得重新提问。检查失败消息保留已存片段并释放用户占用。

**验收**　取得可重放的规划、聊天、工具及异常样例，记录每个异常的已知事实和待验证项。保留旧版回放方法，后续步骤沿用同批输入。真正的提供方故障不得用模拟通过来销项。

### 10.3 M7.2 · 先拆出共享业务逻辑

从 [PythonPlanClient](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/node/PythonPlanClient.java) 的实际调用反向提取。先让两条路径共用业务组件，完成对照后再删旧节点。下表中的新组件按职责命名，可合并已有同类实现。

| 现有耦合点 | 提取或保留的逻辑 | 回归断言 |
| --- | --- | --- |
| `FetchCandidatesNode.filter` | 城市、偏好、必去、排除、有效开放时段、候选顺序与上限 | 对同一快照核对景点和酒店 ID 列表，拒绝越界或被替换的候选 |
| `PlanItineraryNode.PlanVo / assemble` | 把内部传输类型移出节点，按本地快照组装每日行程。沿用 `TripTiming` 复核 | 未知或重复 ID、日期与天数错误、缺失必去项、闭馆冲突不能保存 |
| `WeatherInquiryNode.forecasts`、`MapTools` | 独立天气查询，保留来源、查询时间、按日匹配和超时降级 | 缺预报显示“暂无预报”，不能补造温度。规划和聊天都能调用 |
| `DistanceCalculationNode`、`TripTiming` | 先查明旧版独有算法。保留 v2 对停留、交通、休息、开放窗口和估算标记的独立校验 | 对照开始时间、缺坐标和不可行用例，确认旧基础估算没有覆盖 v2 |
| `RecommendHotelNode.assign`、`CalculateBudgetNode.calculate` | 住宿匹配、房间数和晚数、费用复算、金额类型与估算来源。迁出内嵌 DTO | 区分零价和缺价。无住宿、跨夜、多房、分与元转换、预算冲突均有断言 |
| `TravelPlanState extends AgentState` | 用普通 Java 类型承接候选、预报、行程和摘要。显式映射 Redis 检查点及已封存结果 | 旧快照可读取，v2 可从各节点续做，序列化前后字段、精度和步骤不变 |

- [x] 检查 `TripAdjustments` 对候选、时间表、天气与提案类型的引用。保持锁定项、原版本校验、差异预览、确认、拒绝和撤销。任何行程操作都不修改已创建订单。
- [x] 迁移节点测试至提取出的业务组件，同时从真实 Java 入口回放。比较候选、顺序、起止时间、酒店、费用、警告和持久化结果。中间版本保留旧执行适配，防止拆分与删除同时改变业务输出。

**验收**　Python 规划客户端、提案服务和持久化层不再导入旧节点或其内嵌类型。共享状态不再继承 LangGraph4j。冻结输入下的差异逐项有解释，未解释的业务差异先修复。

### 10.4 M7.3 · 固定 Python 入口，保护在途任务

**先改接管，再改新请求。** [PlanRecoveryTask](chufala-backend/chufala-web/src/main/java/com/hope/chufala/task/PlanRecoveryTask.java) 当前先执行 `reclaim` 再读取任务。单在 [AgentService](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/AgentService.java) 中校验版本已经太晚，旧任务可能被改写批次甚至被判失败。

- [x] 在 [RedisPlanTaskStore](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/task/RedisPlanTaskStore.java) 的接管 Lua 内，将可执行版本判断放到更新活动分数、批次、归属或超时结算之前。新执行器只认 `engine=python / workflowVersion=python-v2 / schemaVersion=1`。同样保护启动和延迟回调。旧版本交给兼容实例，未知版本告警，禁止改标为 v2、删键、重算或写失败终态。
- [x] 用混合版本验证 `java-legacy`（含缺少版本字段和数字 `next`）、`java-v1`、`java-select-v1`、`python-v1`、v2 与未知版本。覆盖心跳过期、保存补偿和并发接管。验证跳过的任务不变且不会堵住后续可执行任务，特别测试超过一页旧任务时的扫描行为。
- [x] 清除新建任务的 Java 默认值、仅选点分支和灰度判断，统一写入 v2 身份。沿用现有 `/internal/v1/plans/advance`、`propose` 和 `stop`。内部 API 版本、工作流版本与检查点结构版本各自独立。保存前仍校验任务、执行批次、步骤、期限与用户。写库丢响应后按 `task_id` 找回唯一历史。
- [x] 聊天从 `ChatService` 直接进入 Python 客户端，保留 `ModelPolicy` 的会员、图片及模型白名单判定。保留关联行程、雨天提案、已完成轮次、附件归属、偏好版本与撤回规则。继续使用 `/internal/v1/chat/stream`、`result` 和 `stop`，校验消息、批次、短期凭证、序号及终态。
- [x] 内部服务地址或凭证缺失、请求超时、失联时，只让相关 AI 操作按原 HTTP 错误或 SSE 失败契约结束。新任务不得长期占用用户，已确认检查点按原规则恢复。保留历史查询和独立确认入口，不向 Java 模型降级。分别检查 `/live`、`/ready` 和聊天上游，规划就绪不能证明聊天可用。

**验收**　从两个不同账号发起新规划和新聊天，均只进入 Python。停掉隔离 Python 实例后，既没有 Java 直连模型的请求，也没有重复工具副作用。恢复后能继续有效的 v2 任务，旧任务仍由兼容版本完成。

### 10.5 M7.4 · 删除旧引擎，保留受控业务工具

- [x] **先替换工具适配。** 固定 [ChatTools](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/ChatTools.java) 当前暴露的工具名称、说明、参数 JSON Schema、必填项和响应。用显式注册的工具与受信执行上下文替换 `ToolCallback`、`ToolContext` 和相关注解依赖。逐一迁移 `BoundedToolCallback`、`ToolUserContext`、`LiveEvidence` 与工具方法。仅允许现有工具集，不把所有地图方法自动开放给模型。
- [x] **保持授权与副作用边界。** 用户、会话、消息归属、调用编号和期限由 Java 校验。拒绝未知工具、越权、非法参数、重复编号、取消后的调用及超过每条消息 8 次的调用。金额保持分，标识符保持字符串。报价卡只能由 Java 发布一次，未经明确确认不能创建订单。工具关闭后不再提供本人订单查询和报价准备，已有报价仍按原独立确认接口处理。
- [x] **删聊天旧实现。** 移除 `PythonChatEngine` 对 `JavaChatEngine` 的构造依赖和回退分支，删除 `JavaChatEngine`、旧提示词、推理客户端、无调用的意图与用量代码。保留 Python 流解析、实时信息校验、工具回传、消息状态与 SSE。检查取消、失败、连接中断后的资源释放。
- [x] **删规划旧实现。** 去掉 `AgentService` 的本地节点注入、分发和旧模型元数据生成。删除 `JavaAttractionSelector`、过渡用 `PythonAttractionSelector`、无引用的选择器接口、六个旧节点及其专属提示词和模型统计。保留 Java 任务执行器、超时控制、进度、取消、最终保存与 Python 用量统计。
- [x] **删双引擎路由。** 在新建、恢复、配置、测试夹具都不再依赖后移除 `EngineRollout` 和只为切换而存在的装配逻辑。保留历史中原样记录的引擎标识。检查是否仍需 `ChatEngine`、`TravelPlanningEngine` 作为业务接口，避免将调度和推理重新混在一起。

**验收**　Java 主源码和生产 Bean 中没有本地推理入口。用工具契约快照逐项对比替换前后，跨账号访问、伪造用户、同一报价并发确认和工具返回后断流都通过回归。每组删除后独立编译并执行对应测试。

### 10.6 M7.5 · 清理依赖、自动装配与配置

以 [M6 依赖清单](chufala-backend/M6.md#旧依赖清单) 为起点。检查 [父 POM](chufala-backend/pom.xml)、两个子模块、启动类、测试配置及打包后的 `BOOT-INF/lib`。按下表分组删减，每组对比依赖树并验证 Spring 上下文启动。

| 分组 | 处理办法 | 通过条件 |
| --- | --- | --- |
| LangGraph4j | 移除 core、spring-ai 桥接、版本属性及相关导入 | 无 `AgentState`、`NodeAction` 和对应运行时依赖 |
| Java 模型 | 移除旧 `AiConfig`、`LLMConfig` 中的聊天模型、advisor、客户端，以及 OpenAI、Ollama、智谱等不再需要的 starter | Java 无聊天模型 Bean、模型供应商直连或对推理密钥的启动依赖 |
| 旧记忆 | 移除 JDBC ChatMemory 自动装配和写入依赖。保留 `ai_message` 的完成轮次和 `AiConversationServiceImpl` 按本人会话清理旧记忆的 Mapper | 旧会话可继续，删除会话时不遗留对应派生记录。不得清空、删表或批量迁移 `spring_ai_chat_memory` |
| 地图 MCP | 沿 `McpConfig`、`MapTools` 和天气调用核对实际 SSE 传输。保留能运行的最小客户端及所需网络依赖，检查 WebFlux、Reactor 是否原来由 starter 间接引入 | 地图可用时取真实工具结果，不可用时按既有规则降级。聊天流可独立运行 |
| 管理员检索实验 | 保持 `/rag/test` 管理员权限和实验集合隔离。将必要的 Milvus、DashScope 嵌入及其配置限制在实验功能内，消除随 starter 装配的聊天能力 | 无实验密钥也可启动主业务。实验仅操作 `test_vector_store`，正式检索仍由 Python 使用 `chufala_travel_guide_v1` |
| 传递依赖 | 核查 Spring AI BOM、工具库、向量 advisor、自动配置排除项和配置绑定。移除无调用组件，记录每个保留项的用途和调用入口 | 不允许因保留 MCP 或嵌入而重新引入可执行的旧聊天或规划引擎 |

**配置变更清单**

- [x] 删除 `AI_PLANNING_ENGINE`、`AI_PLANNING_SELECTOR`、`AI_PLANNING_PERCENT`、`AI_PLANNING_USERS`、`AI_CHAT_ENGINE`、`AI_CHAT_PERCENT`、`AI_CHAT_USERS` 及其属性绑定、示例、过时日志和部署指引。提示升级时移除旧配置，验证遗留值不能重新启用 Java 推理。
- [x] 保留 `AI_INTERNAL_URL`、`AI_INTERNAL_TOKEN`、`AI_CHAT_ORDER_TOOLS_ENABLED` 和必要的地图配置。Python 负责规划和聊天模型、供应商凭证及知识检索参数。Java 只保留模型能力标识、权限、审计所需信息和独立实验必要配置。
- [x] 对照两个模块的 `application.yml.example`、`mcp-servers-config.json.example`、[Python 配置模板](chufala-ai/.env.example)、Dockerfile、README 与 CI。核实每条配置实际由哪个进程加载。不改个人配置，不复制密钥。使用干净目录和打包 JAR 分别验启动，避免本地配置掩盖缺失依赖。

### 10.7 M7.6 · 清理过渡协议，迁移测试与文档

- [x] 圈定旧 Java 和旧 Python 的配套版本，回退时成套恢复。新代码中区分“读取旧数据”和“执行旧步骤”。清除本地执行路径后仍要读取旧行程、消息、分享快照、卡片和终态事件。不能把旧数字 `next` 按新顺序解释，也不能要求用户重新生成历史。
- [x] 核查全部调用方。若 M1 单独选点和 `python-v1` 只剩兼容版本使用，在新版中删除 `/internal/v1/plans/select-attractions` 路由、v1 专属酒店与预算推理分支以及相应过渡提示词。保留 `planning/selection.py`、`attractions_v1.py` 及 v2 所需类型。若仍有独立调用，记录调用方与兼容安排，不能先移除线上接口。
- [x] 同步 [OpenAPI](chufala-ai/openapi-v1.json)、Python 入口与校验、Java 客户端、示例、[回放脚本](chufala-ai/tests/replay.py) 和 [AI CI](.github/workflows/ai.yml)。将 `SelectionReplayIT` 中非法 ID、重复、缺字段、超时等断言迁到 v2 入口后再撤销旧命令。更新步骤、调用次数和模拟模型断言，确保 v2 正常规划只有一次选点推理。
- [x] 将 `EngineRolloutTest`、旧节点测试和回放内的引擎切换用例逐项映射到新测试。保留旧数据夹具和版本隔离断言，补上“旧配置无法切回”“Python 失联”“兼容版本接手”用例。同步 [后端 CI](.github/workflows/backend.yml)、[回归说明](chufala-backend/REGRESSION.md)、根目录与 Python README。M0 至 M6 作为历史证据保留，注明适用版本。

**验收**　新环境仅按当前文档就能启动和回放。CI 不再调用已移除入口，新增断言可捕获旧引擎被意外重新注册、回调越权或恢复机制失效。用例数量变化附迁移对照，不以删测试或扩大跳过范围获得通过。

### 10.8 M7.7 · 从用户入口执行回归

从 [AgentController](chufala-backend/chufala-web/src/main/java/com/hope/chufala/controller/AgentController.java) 发起，经过真实 Java 服务、内部 HTTP、Python 和模拟上游。分别统计单元测试、隔离集成、浏览器与真实服务结果。

| 场景 | 验收条件 |
| --- | --- |
| 规划与恢复 | 杭州样例、60 组组合、硬约束冲突、缺天气、缺住宿、错误批次、模型超时、显式取消、节点中断、写库后丢响应。候选合法、费用可复算、无重复历史，迟到结果不能覆盖终态 |
| 聊天与权限 | 默认 Qwen、会员 DeepSeek、图片豆包、非会员拒绝、越权附件、历史续问、重复帧和中途断流。只带入已完成轮次，当前问题只出现一次，失败后允许主动再问 |
| 页面与 SSE | 桌面与窄屏操作规划页、[旅行顾问](chufala-frontend/src/views/Guide.vue)、[浮窗](chufala-frontend/src/components/SmartAssistant.vue) 和分享页。检查响应头、状态码、事件名、`Last-Event-ID` 补发与过期后读取。断线不取消，重连无重复文字或卡片 |
| 调整、知识与偏好 | 原行程和最新版可读。锁定项、无解、并发版本冲突、确认与撤销正确。分别测试关闭检索、模拟索引和独立 Milvus，过期或冲突资料不引用。撤回授权后不再注入偏好 |
| 报价与预订 | 开关开启和关闭各测一次。仅有草稿时订单数不变，同一签名报价与请求号并发确认 20 次再重试，只有一笔订单，每晚库存仅扣一次。校验取消、支付通知与超时竞态 |
| 无 Python 与恢复 | 在 Python 未启动、执行中失联、恢复后三种状态检查。验证 AI 失败可见、无静默重试副作用、历史与独立确认可用。登录、景点、酒店、订单和模拟支付可独立完成，不向真实渠道发请求 |
| 依赖与升级 | 干净模板、打包 JAR、已有库增量升级和新空库均验证。无旧模型凭证可启动。核查主源码、Bean、依赖树与 JAR，旧模型调用、执行分支和切换配置均为零 |

**复验入口**　从仓库根目录开始。JDK 21、编译目标 17、Python 3.12，Node 版本按前端 `engines`。先按 [M5 隔离复验](chufala-backend/M5.md#隔离复验) 准备独占 MySQL 8、Redis 7，并按需配置独占 Milvus。确认 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT` 对应本轮测试实例。回放会建删随机库、扫描活动任务并模拟过期，禁止指向业务或共享实例。未准备时先跑不依赖这些实例的检查，单列缺口。

```powershell
# 在干净的验证副本中逐条执行，核对退出码和实际测试报告
git rev-parse --verify "049b2ab^{commit}"
git rev-parse --verify "9d26361^{commit}"
Set-Location chufala-backend
mvn -B --no-transfer-progress dependency:tree
mvn -B --no-transfer-progress clean test
mvn -B --no-transfer-progress "-Dtest=CompatibilityIT" "-Dsurefire.failIfNoSpecifiedTests=false" test
mvn -B --no-transfer-progress "-DskipTests" package
Set-Location ../chufala-ai
uv sync --frozen
uv run --frozen ruff check .
uv run --frozen pyright
uv run --frozen pytest -q
uv run --frozen python -m chufala_ai.api.export
git diff --exit-code -- openapi-v1.json
uv run --frozen python tests/replay.py --workflow
uv run --frozen python tests/replay.py --chat
Set-Location ../chufala-frontend
npm ci
npm test
npm run type-check
npm run build
Set-Location ..
git diff --check
```

M7.1 额外跑 M6 的无参数选点回放。M7.6 有意变更协议时先审查并保存预期 OpenAPI 差异，随后对更新后的基准再次导出比对。按 [M6 本地复验](chufala-backend/M6.md#本地复验) 补跑三种知识配置、浏览器脚本与手工操作。核对 `PlanRecoveryRedisTest`、`HotelBookingMySqlTest`、`CompatibilityIT`、`WorkflowReplayIT`、`ChatReplayIT` 的报告，未运行或跳过不能计为通过。

### 10.9 发布、排空与回退

以下操作用于实际环境发布评审。开发阶段在隔离环境演练同样的顺序。

1. **固定可恢复组合。** 记录兼容 Java 包、Python 镜像或可复建源码、前端、配置版本、接口版本和库结构。先用 M7 写出的样例验证兼容版本能读取最新行程、会话、偏好、草稿和订单。不能仅凭 Git 提交号认定回退可用。
2. **在兼容版本上完成切流。** 按第 8、9 节及 [M6 发布条件](chufala-backend/M6.md#仍需满足的发布条件) 分别核验规划和聊天的真实样本、质量、成本与回退。沿用分批及双链路全量后连续观察 7 天的建议，记录实际批准的观察期和结果。单机 `100%` 配置或少量成功请求不能证明线上达标。
3. **停止新增旧执行并核销。** 查 `plan:active` 按版本统计活动任务、失联接管和未对账保存，查聊天生成中消息、在途工具及用户占用。旧任务与未决写入均为零。活动键 24 小时只是保留上限，不能代替查询。规划终态从结束起、聊天事件从创建起各保留 2 小时，兼容订阅服务及 Redis 保留到最后一个旧窗口结束。禁止删键促成排空。
4. **切换服务。** 先使 Python 能服务目标协议，再启用配套 Java。兼容实例与新实例分别使用匹配的内部服务，不能让旧调用方命中删减过的接口。同一聊天执行的流、工具结果和停止请求保持进程一致。验证新请求路由、旧游标续接、取消、历史和独立业务后再退出旧实例，保留可恢复制品。
5. **故障回退。** 出现越权、重复订单、错误金额、事件丢失、版本误接管或质量越线，立即暂停受影响的新请求。涉及订单工具时关闭 `AI_CHAT_ORDER_TOOLS_ENABLED` 并按启动方式生效，独立确认风险另行处置。保留正在执行的实例和数据，核对写入后恢复兼容服务组合，验证历史、游标、库存与订单。仅兼容包可使用第 9 节开关。禁止在 M7 包里切回 Java、反向覆盖数据库或重复提交工具。

### 10.10 交付记录

2026-12-22 · `xgx-dev`，基于 `049b2ab` 的本地工作区。分阶段改动、证据、命令、限制与恢复步骤见 [M7 本地验收与回退](chufala-backend/M7.md)。第 10.2 节保留一项未勾选，原始 Python 日志缺失，未确认三次真实异常的根因。第 10.9 节仍待实际发布审批、观察、排空和回退验证。

最终轮 Java 默认测试 182 项、CompatibilityIT 1 项、WorkflowReplayIT 20 项、ChatReplayIT 三种检索配置各 10 项、Python 226 项、前端 14 项、浏览器 26 项全部通过，报告内跳过 0。未执行 external 真实服务测试。M6 兼容包已在隔离环境读取 M7 写入的数据。旧任务接手验证限于已落库的保存对账。M0 至 M6 的历史路径请在对应版本查看。

执行时逐项更新本节，可将长篇命令输出的脱敏摘要写入 `chufala-backend/M7.md`。每项写明代码版本、涉及文件、复现方式、通过与跳过数量、未解决事项和恢复办法。

| 里程碑 | 必须提供的证据 | 本地执行状态 |
| --- | --- | --- |
| M7.1 | 基线、异常复现与回归用例 | 基线与模拟回归完成，原三次异常缺 Python 日志 |
| M7.2 | 共享职责迁移清单与同输入对照 | 过渡副本 28 项组件、11 项入口回放通过，v2 终态一致 |
| M7.3 | 单引擎路由和混合版本接管验证 | 单一路由完成，205 条混合版本记录隔离通过 |
| M7.4 | 删除清单、工具契约对照和副作用验证 | 旧实现已移除，13 份契约一致，20 路确认仅一单 |
| M7.5 | 依赖树差异、保留理由、模板启动与打包核查 | 依赖 224 减至 185，干净模板与 JAR 启动通过 |
| M7.6 | 协议差异、测试迁移、CI 和运行文档 | 仅保留 v2，OpenAPI 复导一致，两份 CI 已更新 |
| M7.7 | 跨端验收矩阵、隔离回退、未验证项 | 本地通过，兼容包回读与保存接手通过 |
| 正式退役 | 实际环境审批、观察记录、排空结果和回退演练 | 待发布验证 |
