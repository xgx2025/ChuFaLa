# 预算交互 P3 验收与 P4 交接

**P3 的本地存储验收通过，可以在下一次独立对话开始 P4。当前停在 P3。** 基于 `xgx-dev / 60e26ca` 及工作区已有的 P0–P2 文件，未提交、推送、部署或开放试点。阶段依据见[计划第 5、7–10 节](LANGGRAPH_PHASE2_PLAN.md)和 [P2 契约](LANGGRAPH_P2_ACCEPTANCE.md)。

用户仍从 `/guide` 向 `POST /agent/plan` 提交表单，返回字符串任务号，沿用 `python-v2`、schema 1、Redis Lua 和原有进度流。试点仅通过 Spring 服务及假图回执运行到 `SAVING`。没有新增 Controller、Python 路由、定时派发或前端入口。没有把草稿写进正式历史。

## 1. 实现及试点参数

| 入口 | 本包行为 |
| --- | --- |
| [完整建库](chufala-backend/db/chufala_db.sql)、[增量](chufala-backend/db/migration/20261226_plan_run.sql)、[升级说明](chufala-backend/REGRESSION.md) | 完整脚本限新空库。增量只建七张表，含 89 个带中文注释的字段。准入、任务、候选快照、草稿、交互、操作和事件独立保存。用生成列保证每人至多一笔活动任务、每任务至多一个开放交互。候选按任务与内容摘要去重，草稿只追加 |
| [房型投影](chufala-backend/chufala-web/src/main/resources/com/hope/chufala/mapper/BudgetRoomMapper.xml) | 按城市、候选、人数、房间数、状态和全部入住日筛选。逐晚可售量同时受每日库存和扣除在途预订后的基准库存限制。同一酒店按金额及 ID 选一个房型，返回逐晚日期、房型、整数分、`room.price` 和数据库 UTC 采样时间。只读，无补库存、报价或交易。未改 v2 的 HotelMapper |
| [准入](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanAdmission.java)、[普通规划](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/PlanningService.java) | [模板](chufala-backend/chufala-web/src/main/resources/application.yml.example)的 `ai.budget.admission-enabled` 默认 false。开启后，普通规划先在用户行锁下预留任务号并递增序号，提交后执行旧 Redis NX，结果明确才释放预留并交回原派发器。交互创建先查原回执，在事务外取 Redis 占用，锁内再查回执、核对准入序号与未决预留。期间任何普通预留都会使旧读数失效。Redis 与数据库没有分布式事务，未知结果保留预留并阻止新建。全部 Java 实例须同时遵守守卫 |
| [命令事务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanCommands.java)、[Mapper](chufala-backend/chufala-web/src/main/java/com/hope/chufala/mapper/PlanRunMapper.java) | 本人加锁后先查幂等回执，再检查期限、基版、开放交互和 Java 签发的选项。创建摘要用整数分和原偏好版本。决定同键同载荷返回首次 202 的内容，跨动作或载荷冲突拒绝。消费必须改动一行。取消与封存共用行锁。到期写终态及事件后返回过期原因，避免抛错回滚到等待 |
| [执行事务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanWorkers.java)、[复核](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/BudgetReview.java) | 每次只认领一个操作，持久化步骤增量、用量、操作输入摘要及父指针。核对 Java 提供的第五步快照、已签发差异、候选、锁定项、日程和分项。执行权、进程绑定、版本、输入、图代或父指针不匹配均拒绝。接管增加 epoch，保留逻辑操作和图线程，只允许以匹配的 inspect 回执入账。失联不自动重发。等待清租约，封存锁定唯一结果，显式接受复用当前草稿 |
| [账本](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/RunLedger.java)、[扫描](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanRunScanner.java)、[本人查询](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/budget/PlanQueries.java) | 事务内写业务数据、公开快照和事件。分页扫等待期限，逐笔锁内重新取 MySQL 时间。可运行候选只含队列、到期租约和明确未发往图的待核价操作。无 Redis 扫描。列表支持创建键和分页。读取也结算过期。回放在高水位内按序读取，断档、越界、无游标、末尾或超过 512 条返回当前快照 |

**本地可调假设。** 一人一笔，等待仍占业务名额。每轮最多 24 小时，累计等待最多 72 小时，按中国标准时间允许出发日当天继续，截止取三者最早值，相等即过期。初稿活动 300 秒，每次选择和单节点 75 秒，活动总计 450 秒。租约 60 秒，每操作至多接管两次。提供续约方法，15 秒定时续约由 P5 调度。等待时长不计入活动时长。有效修订至多两次，核价刷新至多两次。复核暂不可用时，原操作在调用图前最多再查两次，间隔 5 秒，仍受活动期限限制。远端执行结果不明单独进入待核对。

**变价边界。** 价格或房型变化废弃已消费选择。刷新操作只引用中断和新快照，不含旧方向。仍需等待时更换交互和选项，变价换草稿，修订数不增加。若复核后费用齐全且达标，P2 的 `checkWait` 没有对应的重确认原因。P3 把该刷新回执保存在 `CONFIRM_REQUIRED`，任务停在 `RECONCILING`，保留原草稿，禁止自动保存或重发。此分支需要在 P5 联调前确认产品语义及三端契约。

## 2. 本地验收

使用 Windows、JDK 21（Java 17 编译目标）、Maven 离线缓存、锁定的 Python 3.12 环境和本机 Node。AI 的 `uv.lock` Git 对象为 `261051bbdd983919900774c1fa5143e885216be2`，旧 OpenAPI 与 HEAD 同为 `41f0a7f845322c035aca2d9884721e417dafd692`。MySQL 8、Redis 均使用新临时目录和随机回环端口，先核对 MySQL 数据目录与 Redis 进程号，再只向测试子进程传专用端口及随机密码。未读业务库。合成身份、合成快照、假图、模型及外部服务模拟。实例结束后关闭，临时库和数据目录清理。

[BudgetRunMySqlTest](chufala-backend/chufala-web/src/test/java/com/hope/chufala/infra/budget/BudgetRunMySqlTest.java) 使用两个独立 Spring 上下文、MyBatis-Plus、同一个临时库及 Redis。确认 Spring AOP 代理生效。测试直接检查库内行数与公开 DTO，HTTP 状态仅按 P2 原因码核对。

| 验证 | 结果与限制 |
| --- | --- |
| 建库与旧库 | MySQL 客户端分别加载完整脚本、`60e26ca` 旧脚本加合成 v2 及空 task_id 历史再增量。两库均 7 表、89 列、缺注释 0，原两行未变。另由 [CompatibilityIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/CompatibilityIT.java) 从 `9d26361` 顺序升级，按列、默认值、生成表达式、注释和索引比对空库。刻意重复插入创建键、活动用户、草稿来源、开放交互、操作请求键、逻辑键和事件去重键均被对应索引拒绝 |
| 采价与占用 | 合成两晚跨日，排除单人房、停用房和次晚售罄房。两晚同为 301，单价 30001 分，时间及来源可回读。库存变化后不再返回。普通与交互并发准入仅一方成功；预留未决、旧准入序号阻断创建。Redis 原任务分数不变，交互任务在 Redis 无记录。测试中的 Redis、假图边界均断言没有活动事务 |
| T4 | 8 路同键创建仅一笔。20 路同键决定返回同一回执，20 路不同键争同交互只有 1 笔成功、19 笔冲突。杭州样例 d1 为 111000 分，选 B 后 d2 封存，修订 1、决定 1、草稿 2、历史 0。重发初次决定取回原响应，旧卡不能影响新任务。用 MySQL 触发器强制事件插入失败，分别确认草稿、交互、操作、状态和游标均回滚，原操作可重试 |
| T5 | 其他用户的读取、列表、回放、选择与取消隔离。旧偏好版本被拒，重发创建不重新应用已撤回偏好。伪造选项、候选、价格、另一分支、工作流、schema、图修订、图代、输入摘要或父检查点不推进。表单非法字段由 P2 契约测试覆盖。试点未运行登录拦截器 |
| T6 | 调整隔离库时间字段模拟等待超过 3 小时，仍无运行接管。核对 24h、累计 72h、上海时区出发日及活动期限。连接内固定 MySQL 时间，截止前 1ms 可等待，等于截止时过期。扫描与提交竞争只有一个过期事件，列表、快照、提交均可独立结算。取消和封存并发仅一方胜，晚到不入账。800 元两轮后 85000 分停在 WAITING_FINAL，明确接受复用 d3，历史仍 0。变价、同价换房、降价达标和复核失败分支均通过 |
| T7 | 两个 Spring 上下文争同一过期租约只有一个获权。旧持有者续约及提交失败。新批次检查相同操作及线程，禁止未经查证直接提交。模拟错误 boot、旧 epoch、过期持有者、两用户并行和未知结果待核对。没有启动两台 Java 进程或试点 Python 进程 |
| T10 | 本人列表、按创建键找回、分页、高水位、连续补发、缺号、不可投递、无效或越界游标、等待及终态末尾快照均通过。公开事件不含线程、中断、内部摘要和身份。只验事件源，未开启试点 HTTP SSE |
| Java 与旧入口 | 默认 Maven 套件 347 通过，含本包 21 项，零跳过。兼容 HTTP 套件 1 项通过，使用合成登录、真实旧拦截器和回环服务。无试点 handler、无默认准入 bean、无试点写入。原规划回放 21、聊天 12、双 Python 进程 Java 子集 4 项均通过，零跳过。双进程脚本另通过 20 次投递、20 次取消、20 次规划竞争、错误绑定与同址重启。这是旧协议的证据。回放使用模拟上游，保持六步、调用计数及杭州自动换房 990 元断言 |
| 契约与浏览器 | Python 402 项通过，三份导出核对、Java 回写 36 份通过。前端 26 项通过，类型检查和 Vite 构建通过。旧 `/guide` 在无头 Chrome 1440×900、390×844、320×844 通过，含提交、断流、取消、游标及历史恢复。浏览器拦截业务请求，未联通真实用户或试点服务 |

首个 1000 元合成输入的稳定轨迹可在 `t4ConcurrentSameKeyReplayAfterD2AndNoHistory` 复核。以“创建键、选择键、原操作”关联断言，运行时 UUID 不写入文档。事件 1 创建，2–11 五步认领及排队，12 首次认领图，13 等待，14 已受理，15 恢复认领，16 封存。此路径的图回执来自 P2 合成样例，真实模型请求 0，草稿摘要是占位值。MySQL `JSON_STORAGE_SIZE` 抽样中，首版预算输入 1952 字节、草稿 588 字节、公开快照 1304 字节。未含行、索引、完整事件链和备份成本，不用于推算生产容量。

### 复验命令

从仓库根执行。数据库部分先按[隔离要求](chufala-backend/REGRESSION.md#复现)核对独占实例身份并在测试进程内设置 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。禁止共用业务实例，回放会建删随机库并扫描 Redis 活动任务。使用已就绪的依赖缓存和合成配置。逐条检查退出码和测试计数。

```powershell
$env:UV_OFFLINE='1'
$env:PYTHONUTF8='1'
$env:UV_CACHE_DIR=Join-Path (Get-Location) 'target/p3-uv-cache'
Push-Location chufala-backend
mvn -o -B --no-transfer-progress test '-Dtest=BudgetRunMySqlTest' '-Dsurefire.failIfNoSpecifiedTests=false'
mvn -o -B --no-transfer-progress test
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
Pop-Location
Push-Location chufala-ai
uv run --frozen python -m chufala_ai.api.export --check
uv run --frozen pytest -q --tb=short
uv run --frozen python tests/verify_budget_wire.py
uv run --frozen python tests/replay.py --workflow -o
uv run --frozen python tests/replay.py --chat -o
$env:MAVEN_ARGS='-o'
uv run --frozen python tests/dual_replay.py --java
Pop-Location
Push-Location chufala-frontend
npm.cmd test
$env:GUIDE_DIST='node_modules/.tmp/p3-guide-dist'
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
Pop-Location
```

浏览器沿用 [P2 复验命令](LANGGRAPH_P2_ACCEPTANCE.md#复验命令)末尾的 `python -B -X utf8 -` 回环静态服务脚本，在前端目录使用上述 P3 构建。MySQL 客户端另用 `mysql --no-defaults --protocol=tcp -h127.0.0.1 -P<独占端口> -uroot -N -B --default-character-set=utf8mb4`，通过标准输入在专用新空库分别载入完整脚本和 `git show HEAD:chufala-backend/db/chufala_db.sql` 当时的旧快照及增量，复验时将 HEAD 固定为 `60e26ca`。在两库分别核对 `information_schema.columns`，检查旧历史。自动化测试进一步覆盖增量与完整建库 DDL 一致及唯一冲突。

另在仓库内的一次性干净副本，仅复制三个 POM、两个模块源码与测试资源、数据库脚本及配置模板。保留未提交的试点源码，排除个人配置。以下两条命令均通过，检查 JAR 中没有真实应用配置，打包服务完成旧行程及会话 HTTP 回读。此项重跑同一兼容用例，不计入 347 项。

```powershell
mvn -o -B --no-transfer-progress -DskipTests package
$env:CHUFALA_TEST_PACKAGED='1'
mvn -o -B --no-transfer-progress '-Dtest=CompatibilityIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

**失败与修正。** Windows 沙箱 Redis 报 WinError 623，改用独占本机回环进程。旧表名的引号差异导致测试夹具找不到预订表，修正提取并核对重新编译的类。MyBatis 同名草稿映射冲突，拆分为读草稿和追加草稿。认领与封存、待核价与再次认领曾分别触发事件唯一键冲突，现按批次分配不同序号，保留唯一约束。打包临时副本首次漏掉父 POM，修正文件筛选并在复制前断言父 POM 存在。以上均已重跑通过。仍有 Starlette 测试客户端弃用、Java 日志提供者及 Vite 大包提示。

## 3. 回退及后续边界

- **停用及对账。** 本包默认没有新建入口，模板守卫关闭。隔离验证停止后保留迁移文件，不对业务库执行任何 SQL。已有试点记录时，先禁止新建，用[只读脚本](chufala-backend/db/inspection/plan_run.sql)检查状态、未决准入、核对积压和缺失引用。再按本人、任务、原操作、原进程核实 Redis 与持久化结果。未确认前不能自动释放预留、转普通规划或重发模型。排空在途和未决预留后才撤守卫，保留表及回读能力。正式保留期、清理、停机补偿、生产容量、备份恢复责任和灰度规则均待批准。
- **P4 可以独立开始，未执行。** 下一对话先核对工作区和 [P2 内部协议](chufala-ai/openapi-v2.json)、[离线图对照](chufala-ai/experiments/budget/README.md)及计划 5.3、7、8 节。仅实现 Python 持久图、凭据去重、模型调用意图、boot 绑定、inspect 和 stop，隔离初始化，关闭图能力时 v2 正常。以 T1–T3、T7–T9 独立 HTTP 测试为准。沿用 `budget-lg-v1 / 2 / budget-pilot-1`。线程按任务和图代固定，逻辑操作及输入摘要跨接管不变。须在互斥下核对原操作与父链，明确接管后 inspect 的 epoch 回显规则。P3 用当前持有者的 epoch 构造匹配回执，旧 worker 不能直接补交。P2 示例摘要和 P3 的本地 JSON 摘要均不能当作跨端已验证凭据。
- **P5** 才接 Java 真实候选与逐晚复核、前五步完整业务校验、图 HTTP 客户端、调度续约、查证及安全恢复、控制器鉴权和最终历史。先确定上文变价达标的重确认契约。要验证从登录用户提交到正式历史的全链路，含拒绝错令牌、丢响应、旧 owner、过期、错误分支、Java 一次性保存与原始 v1 核对。封存后历史写入、编辑、撤销、聊天和交易权限均由 Java 管理。
- **P6** 验证真实试点 SSE、浏览器半帧、乱序、静默、跨标签和切账号、两宽度重连、等待及保存展示。**P7** 再验双 Java 与双 Python 进程、同址重启、错投 stop、崩溃窗口、备份恢复、监控和灰度回退。未接真实账号、真实模型、生产存储或真实交易。未重跑 P1b 性能对照、其他资料检索组合及完整聊天浏览器矩阵，本包未修改这些路径。未触发远端 CI。

**交付判断。** 沿用 P1b 的离线恢复证据，业务净收益未定。P3 只通过本地 Java 存储与事务验收，尚未证明试点单实例闭环、多进程接管、真实登录与真实模型效果，未获放量许可。
