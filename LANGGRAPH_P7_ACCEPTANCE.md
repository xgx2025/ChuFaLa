# P7 双实例、故障恢复与回退验收

**2026-12-27 · 隔离演练。** 基线为 `xgx-dev` 的 `60e26ca851300710cd068875fbc66472034f771d` 加保留的 P0–P6 工作区。Java 和 Python 仍用 `budget-lg-v1 / 2 / budget-pilot-2`。普通入口固定 `python-v2`。配置模板保持准入、恢复、图能力关闭，交互新建 off、名单空、比例 0、DSN 空。本轮没有修改正式保存逻辑、交易权限、业务接口或依赖锁。未提交、推送或部署。

## 1. 如何复验

先读[计划 §8–9](LANGGRAPH_PHASE2_PLAN.md#8-验收手册)和[独占环境要求](chufala-backend/REGRESSION.md#p7-双实例故障回放)。开发机使用 JDK 21.0.9、Maven 3.9.10、Python 3.12.12、另一个安装 Playwright 的 Python 3.10、无头 Chrome、Node 24.19.0。Git 对象前缀为 `uv.lock 33037d71`、`openapi-v1.json 41f0a7f8`、`package-lock.json 3b8b05eb`。

- 每轮由本机包装脚本在忽略目录新建独占 MySQL 8.0.41、Redis 5.0.14，随机口令和回环端口，核对 MySQL 数据目录、Redis 进程号才传入 `CHUFALA_TEST_MYSQL_PORT`、`CHUFALA_TEST_MYSQL_PASSWORD`、`CHUFALA_TEST_REDIS_PORT`。P7 入口再拒绝已有业务库或 Redis 数据。测试中另建临时 PostgreSQL，核对其数据目录。结束时清理自建进程、临时凭据和这些测试库。保留项目原有文件。
- [回放入口](chufala-ai/tests/budget_replay.py)和[进程管理](chufala-ai/tests/budget_cluster.py)用 [BudgetDualIT](chufala-backend/chufala-web/src/test/java/com/hope/chufala/BudgetDualIT.java) 准备五个合成账号、相同 JWT 密钥和候选。Maven 准备完成后两个独立 JVM 分别启动 Spring、定时扫描和事务服务。两个 Uvicorn 进程各有独立 boot，同用一套专库。每个 Java 到固定回环代理，代理可暂停派发、延迟回包、丢响应或切换目标。普通 v2、图、查证和 stop 都经实际 HTTP。只有模型上游用进程内合成传输，天气无真实来源。
- [浏览器](chufala-frontend/tests/budget_browser.py)从登录页进入，静态代理轮转两台 Java，业务请求透传。回放只在临时目录传递合成页面会话。后续[并发请求与快照核对](chufala-ai/tests/budget_dual.py)复用这些登录会话，经真实鉴权、HTTP 和 SSE。禁止跨账号读取。双进程用例未用 MockMvc 或注入身份。另列的低层故障、虚拟时钟、单实例服务和浏览器模拟测试有各自边界。
- [故障脚本](chufala-ai/tests/budget_faults.py)按操作、草稿、受理回执、事件和历史检查。日志仅列合成编号和摘要前缀。进程日志、截图、备份、口令和令牌均不进入版本控制。

从仓库根目录运行，前提是依赖已缓存、专用实例已验证。先用全新专用服务跑双实例，其他会写入 Redis 的回归另起专用服务。Windows 的临时目录和编码设置沿用 P6。

```powershell
$env:CHUFALA_TEST_BROWSER_PYTHON=(Get-Command python).Source
$env:GUIDE_DIST='node_modules/.tmp/p7-guide-dist'
Push-Location chufala-frontend
npm.cmd test
npm.cmd run build -- -- --outDir $env:GUIDE_DIST
python -B -X utf8 tests/budget_browser.py --mock
Pop-Location

Push-Location chufala-ai
uv sync --frozen --group graph-test
$env:LC_ALL='C'
$env:PYTHONUTF8='0'
$env:PYTHONIOENCODING='utf-8'
$env:TEMP=(Resolve-Path .venv).Path
$env:TMP=$env:TEMP
uv run --frozen python tests/budget_replay.py --dual --browser
Pop-Location
```

[AI CI](.github/workflows/ai.yml)新增前端触发、构建、Chrome、历史与客户端检查。先跑新鲜服务上的双实例，再跑图故障、跨语言、单实例和模拟页面。CI 命令显式加 `--group graph-test`。缺服务、图依赖、旧提交、构建产物或浏览器均应失败。远端未执行。

## 2. T1–T12 的证据边界

| 场景 | 验证层次与结果 |
| --- | --- |
| T1 | 页面提交杭州两日游。普通 v2 自动换住宿为 990 元。交互 d1 为 1110 元、两项可选、历史 0。A 到 990 元、B 到 970 元，各 d2、历史 1，原必去展馆保留 |
| T2 | 真实 HTTP 拒绝负数和三位小数，模型计数不变。Java 和 Python 契约、预算工作流另验相等、少一分、零、多房、部分入住、零晚、免费与缺价 |
| T3 | 页面按 800 元走 A、B，d3 为 850 元，修订 2，待确认无历史。接受后历史 1，取消为 0。价格降到 180 元后必须换卡，即使已达标也要重新确认。服务与图回放补无解、仅必去、不可重复、库存变动、额外修订及缺价 |
| T4 | 跨 JVM 按相同创建键返回同一任务，20 路相同决定返回同一操作。原键换选项、换键抢旧卡均 409。变价后的旧标签不能覆盖新卡 |
| T5 | 匿名 401，乙查询甲的快照、订阅、取消、选择、历史均 404。本人列表无他人记录。伪造主体、金额、候选和图修订 422，旧偏好 409。过期令牌与刷新令牌由单实例鉴权回归补验 |
| T6 | 页面明确取消、期限推进后刷新为过期，各无历史。真实保存中取消 409。300 秒、两小时、总等待、出发日和过期竞争由存储层时钟及事务测试覆盖，未实等完整期限 |
| T7 | 桌面 d1 关闭后停掉该 Python，390 宽度新会话由另一进程继续。两台 Java 在已扫描同一过期记录后同步放行。核对一笔接管、原图线程和父指针。旧 epoch、同址旧 boot、错投 stop 和多账号隔离见下文 |
| T8 | Java 送达前退出、图 CHECKPOINT 后回执前退出、回执落盘后旧响应迟到，均保留原操作和核价凭据。缺失图头时隔离，不自动重开。独立图套件另验 saver 写连接中断、应用差异后崩溃、旧修订、祖先损坏与有完整证据的离线重建 |
| T9 | 模型结果已存后丢内部响应，Java 读回并继续。模拟供应商计数后丢响应，未知状态不重发。无候选失败、调用 0。图套件补队列满、超时、无 usage 和模型过程中进程退出 |
| T10 | 真浏览器断网重连、重开、切号、双标签、三种宽度和鉴权 SSE。原序列逐帧与本人快照对照。半帧、重复、乱序、跳号、静默、清缓存和终态丢失由单独的模拟浏览器故障覆盖 |
| T11 | 正式历史编辑至第 2 版，读取引用和分享页。单实例事务回放另在提交完成后抛出连接异常，复查原版和编辑不被覆盖。旧空任务号、未知 Redis 任务、恢复扫描、聊天、提案、报价幂等与库存回归分层核对 |
| T12 | 同时保留 RUNNING、WAITING_CHOICE、SAVING，停新建、断开图库新连接，再恢复、排空并在副本上运行旧制品，详见下文 |

## 3. 进程接管与凭据核对

**末轮双实例脚本退出 0，全部检查执行。** 两个 Java 进程与两个独立 Uvicorn 进程均有不同 PID，Python boot 不同。浏览器这一段生成 6 笔交互任务、10 次决定请求、1 次显式取消和 14 次订阅。随后使用同一批页面登录会话做故障联调。下表列合成证据。草稿摘要为 MySQL `content_digest` 前 12 位，操作和任务取前 8 位。

| 场景 | 任务 / 操作 | 草稿摘要 | 草稿版 / 末序号 / 历史 | 结果 |
| --- | --- | --- | --- | --- |
| 换住宿 | b8ad3d8f / ecdf8d21 | 39eeb4950048 | 2 / 17 / 1 | 990 元 |
| 停原 Python，窄屏换景点 | 6ee34b09 / c08142b5 | 2948d938f9da | 2 / 17 / 1 | 970 元，离线重连。编辑后按原键重取回执，旧卡 A 返回 409，正式版 1、2 均可读 |
| 先 A 再 B | 40fd460e / 40fe632b | 1d6ce68f36e3 | 3 / 23 / 1 | 明确接受 850 元 |
| 先 A 再 B 后取消 | 776aeac3 / 23026a50 | a7052986a18f | 3 / 20 / 0 | 未保存 |
| 过期 | 07f5ca30 / ea623c2a | c40434a56fc9 | 1 / 14 / 0 | 未保存 |
| 变价 | 8157046b / 387d8fc3 | 7484c310a5d5 | 2 / 22 / 1 | 两次查询新卡序号均为 18，另行明确确认后保存 |
| 同键并发 | 6044fba6 / eb6dc85b | 1b811843827f | 2 / 17 / 1 | 两实例 20 个回执相同 |
| Java 已核价，发出前退出 | f6669c44 / b9eda9f7 | 5abda15a1607 | 2 / 18 / 1 | 两个调度器同时争抢，查明未送达后只派发一次，1172 ms |
| Python 回执已存，Java 迟到 | ef464342 / 4559ceaa | 52af3241c5bf | 2 / 18 / 1 | 同伴取回原结果，放行旧响应后快照无变化，937 ms |
| 图已落盘，封存回执前退出 | 19d21581 / 0a207030 | 4d86aa73415e | 2 / 18 / 1 | Python 退出 37 后终止对应 Java，同伴从 CHECKPOINT 取证，781 ms |
| 模型结果不明 | 1d881da8 / 6744e431 | 无 | 0 / 5 / 0 | RECONCILING，无自动重发 |
| 已受理后缺图头 | bbd6a2ec / e03ca4bd | e6e37fa81a12 | 1 / 16 / 0 | RECONCILING，保留决定和原卡证据 |

三笔接管均从 epoch 7 到 8。脚本在**隔离库**推进租约截止时间，并未等待自然超时。统计从推进到 HTTP、SSE、MySQL 三处核对结束，不含启动和等待租约的时间。每笔恰有一次成功的当前操作 inspect、一次接管、一条已消费交互、同线程同父链，核价凭据和原输入摘要一致。回查原操作时不改造旧回执。无执行证据的两个故障按隔离预期统计，未计作完成或自动恢复成功。

**停止和不确定性。** 同址启动的新进程拒绝旧 boot 的 resume 和 stop。另一进程收到错投 stop 返回 409，按未确认记录，正确 boot 下错误操作代次返回 not_running。原进程仍有在途调用，明确取消后向原绑定停止得到 signalled，任务 `07246b30` 无历史。取消不能证明供应商没有计费。PostgreSQL 中 2 个 UNKNOWN 分别对应此次取消和模拟供应商丢响应。Java 的 2 个 RECONCILING 分别对应供应商丢响应和缺图头，两组不可直接相加。图头缺失用例只移除一个隔离样例的检查点，随后按原记录还原，inspect 为 NOT_FOUND，错误图代和父指针均拒绝。未代替用户重选，未自动解封。离线重建证据来自独立图测试，没有把重建做成线上自动恢复。

## 4. 增量、备份和回退

1. 从基线提交取旧建库脚本，仅在随机新库执行。保留一条空 task_id 历史，先以 mysqldump 备份并恢复到另一个随机库，再在测试原库应用 [20261226_plan_run.sql](chufala-backend/db/migration/20261226_plan_run.sql)。新增 7 张表，旧记录仍在。CompatibilityIT 另验新建与升级结构。
2. 用回环代理暂停一笔 start，用临时 MySQL 触发器拒绝正式历史插入让另一笔保持封存，再留一笔等待。停新建时 `2e08a508` RUNNING、`8d38f977` WAITING_CHOICE、`96f3d0ec` SAVING，各 1 笔。两个 Java 都拒绝新交互请求 403，保存中取消 409，跨用户决定 404。通过同一临时 PostgreSQL 的管理连接暂停图库新连接，两进程均报告存储不可用。提交原卡返回 503，快照原样保留。解除写入故障后封存结果完成一次保存，原回执可查询。图仍离线时普通 v2 跨 JVM 提交、订阅、查询成功，990 元。
3. 恢复图连接后，运行任务到达等待后由本人取消，原等待任务明确选择后保存。停新建至这批在途排空共 4672 ms，剩余活动与未决 v2 预留均 0。此时才停恢复。此窗口在故意制造后续两笔待对账样例之前。
4. 用 pg_dump 和 pg_restore 在临时实例中另建副本，对照 budget_task、budget_operation、checkpoints、checkpoint_writes、checkpoint_blobs 五表的完整行。MySQL 再做一次备份，在新库比对操作、草稿、事件、正式历史、编辑版本。仅在恢复副本启动从基线归档离线构建的旧 Java 可执行包及同提交的 Python 源码。旧 Python 沿用本轮锁定解释器和依赖。前端保留当前兼容页面。390 宽度重新登录、读取换景点后的正式第 2 版，再用普通入口保存一笔 990 元行程。历史增加 1，原操作表无变化。归档、打包、启动、页面核对及退出共 48672 ms，不含备份耗时。
5. 主测试库和回退副本各核对酒店、景点、票项、预订请求、支付、会员支付、代金券订单、逐晚库存均 0 行，两房型库存总量仍是 16。未发起真实交易。回退未删新表、清 Redis 或用旧应用覆盖原图。测试退出仅销毁自建隔离环境。

**现场处理顺序。** 所有实例先停新建。保留准入、本人查询、待办与原版图，完整性可疑时再暂停认领与决定。用[只读巡检](chufala-backend/db/inspection/plan_run.sql)核对状态、队龄、未决预留、过期租约、草稿、交互、事件及历史。另核对 Redis 与图端原凭据。未决保存只按本人、任务和冻结结果查正式原版。UNKNOWN 不允许按超时重算。任何串号、错版、重复保存或交易副作用立即停止，保存或对账积压超过 5 分钟建议告警。没有消除在途和对账风险前保留兼容实例与全部证据。现场配置变更需逐实例确认，测试文件开关不能证明生产配置传播或滚动重启时长。


## 5. 末轮指标与判断

合成任务按 taskId 计，用户选择按 operationId 去重，事件按任务和序号核对，推理按独立 callId 与模拟上游的计数器互证。

- 18 笔中完成 11、取消 3、过期 1、无候选失败 1、对账 2。11 笔完成各一条正式历史，其他任务均无历史。未发生重复完成、旧回复覆盖、越权读取或交易写入。末次巡检等待 0、保存 0、对账 2，最老对账 3814 ms，超过 5 分钟 0，过期租约、未决预留、缺事件、错交互、缺草稿、历史不符和阻止投递均 0。
- Java 操作 116 条，决定 17 笔，受理事件 17 个。16 笔到达下一张卡或完成，1 笔因图头缺失留在对账。三笔接管均复用原操作。图操作 111 条，其中 DONE 108、CHECKPOINT 1、UNKNOWN 2。CHECKPOINT 对应回执前退出的最终图头，读回可证明结果，未伪造 DONE。
- 17 笔交互任务各触发一次模拟推理，17 个不同 callId，与模拟上游计数相符。无候选 0 次，预算轮和恢复额外 0 次。15/17 有 usage，覆盖率 88.2%，价格覆盖 0/17，成本未知。另有当前普通 v2 两次和旧制品一次，分别单列。无真实模型、流量、费用和用户收益结论。

下表单位为毫秒，复用 [report.times](chufala-ai/src/chufala_ai/report.py) 最近秩算法。注入故障、重启和竞争的耗时保留在样本中。首屏计时从开始填表至可见两个选项，包含自动化输入。Java 活动计时不含卡片等待，封存至完成单列。

| 口径 | n | P50 | P95 |
| --- | ---: | ---: | ---: |
| 创建至首卡，MySQL 事件 | 15 | 2157 | 6196 |
| 浏览器首卡，含填表 | 6 | 3328 | 4593 |
| 受理至下一张卡或完成 | 16 | 530 | 10825 |
| 入队至认领 | 113 | 255 | 303 |
| 完成任务的活动时间 | 11 | 2959 | 12886 |
| 完成任务的已结算等待 | 11 | 1500 | 9074 |
| 封存至完成 | 11 | 219 | 2151 |
| 完成任务日历时间 | 11 | 5788 | 13281 |
| 代理成功返回的选点步骤 | 15 | 47 | 953 |
| 成功返回的图 start，含检查点 | 15 | 78 | 94 |
| 成功返回的图 resume，含检查点 | 15 | 93 | 110 |
| 成功返回的 inspect | 7 | 47 | 63 |

代理计时从向上游发起请求至收完响应，失败和未返回的请求另按故障记录。不拆分 saver 写入、网络、工具和模型净耗时。未做可比负载的 v2 性能基准，未按真实费用、用户偏好或预标可行性分层。不能将这批数据用于判断 99% 恢复率、110% 成本与时延建议值或 7 日稳定性。

## 6. 回归与复盘

本机实际使用忽略目录的临时包装脚本。根目录执行 `python -B -X utf8 target/p7_validation.py browser` 复核前置基线，同命令参数 `pg p5b unit workflow chat dual compat`、`p7`、`chatoff packaged browser` 和 `p3` 分组执行。每组使用独占实例，成功轮退出码均为 0。第 1 节给出不依赖包装脚本的双实例复现步骤。以下按套件列结果，不把子套件和重复运行相加。

| 命令与位置 | 末轮结果，退出 0 |
| --- | --- |
| AI 目录 `uv run --frozen python tests/budget_replay.py --dual --browser` | 全流程完成，Maven 准备 1 项，旧包离线构建成功，无条件跳过。脱敏日志在本机 `target/p7-stream.log`，截图在 `target/p7-browser/`，含 restored、saved、old-share 和 old-v2 |
| 同目录 `uv run --frozen --group graph-test python -m pytest tests/budget_http.py tests/budget_java_http.py -q -s` | 35 通过，含 Java 发送实际 HTTP 的 BudgetWireIT |
| 同目录 `uv run --frozen --group graph-test python tests/budget_replay.py` 分别加 `--workflow` 与 `--browser` | 23 通过，单 JVM 浏览器 1 通过。单实例基线 69.70 秒，最终构建复跑 69.75 秒 |
| 后端 `mvn -o -B --no-transfer-progress test` | 389 通过，含契约 172。更新只读巡检后用 `-Dtest=BudgetRunMySqlTest -Dsurefire.failIfNoSpecifiedTests=false` 重跑存储 22 通过 |
| AI 目录 `uv run --frozen python tests/replay.py` 加 `--workflow -o`、`--chat -o`，另设 `CHUFALA_TEST_KNOWLEDGE_OFF=1` 重跑聊天 | 21、12、12 通过。原双进程 `uv run --frozen python tests/dual_replay.py --java` 配合 `MAVEN_ARGS=-o`，4 通过 |
| 后端 `mvn -o -B --no-transfer-progress -Dtest=CompatibilityIT -Dsurefire.failIfNoSpecifiedTests=false test` | 1 通过。在干净测试副本 `mvn -o -B --no-transfer-progress -DskipTests package` 后设 `CHUFALA_TEST_PACKAGED=1` 重跑 1 通过。打包命令本身不计测试 |
| AI 锁定环境 `python -m pytest -q --tb=short`、`ruff check . ../chufala-frontend/tests/budget_browser.py`、`pyright`、`uv lock --check`、`python -m chufala_ai.api.export --check`、`python tests/verify_budget_wire.py`、`git diff --exit-code -- openapi-v1.json` | 446 通过，静态、锁、导出、v1 检查通过，43 份 Jackson 输出回读一致 |
| 第 1 节前端测试和构建，另跑 `python -B -X utf8 tests/m7_browser.py` | 30 通过，类型和打包通过。预算模拟故障 1440、390、320 通过。旅行顾问及浮窗各 1440、390 的失败、停止、重放、报价确认重试通过，使用合成响应 |

上述测试报告零失败、零跳过。未执行远端 CI、实体手机、真实长等待、实际负载均衡、生产备份恢复、真实授权账号与模型、线上交易或放量。未重跑独立 P1b 对照和旧 guide-browser 全套，普通入口由本轮当前与旧制品的实际登录流程覆盖。

**调试记录。** 沙箱启动 Redis 报 WinError 623，使用获准的独占回环进程。双实例初版两次因 Druid 启动报 url not set 退出 1，改用已验证的 Spring 参数初始化，再加载测试开关。图故障演练中，禁止从目标库自身关闭连接、测试夹具未直接暴露 dsn、进度流按 JSON 解码、模板库被占用，各使一次试跑退出 1。改用临时实例的管理连接与既有图 DSN，区分 SSE 和普通响应，及时关闭管理连接并按 template0 恢复。Ruff、Pyright 首轮有导入、类型问题，修正后均通过。保留原有日志绑定、HTTP 升级请求及前端包体积警告。末轮脚本以完整执行结果为准。

## 7. 放行结论与下一阶段边界

**P7 本地隔离验收通过。P8 未放行，未启动。** 技术回放表明特定故障下可按原决定恢复，也能在证据不足时停止。两个故意隔离样例不构成自动恢复成功，正式环境如出现此类记录必须先对账。

1. 先落实专库备份、容量、清理、保留、停机补偿和对账责任人，以及预算范围、达标与超支保存规则。确认模型预算、样本和阈值，单独授权真实测试账号、候选、设备与模型后才进入真实验证。
2. 按计划 §9 取得可比的 v2、图和无图对照。逐笔核对费用、调用凭证、硬约束、恢复去向和待办。安全底线无例外，未决保存不得带入下一档。达到建议样本量、完整等待窗口和稳定观察期仍需另行评审，不能自动放量。
3. 现计划要求 P7 放行后才可实施 P8。若另行批准独立的纯离线预研，可先限定为 P8.1 的固定文本样例与确定性校验，验证人均转同行总额、日期歧义和用户纠正，保持不注册路由、不触发规划。该建议没有执行，也不能替代真实门槛。
