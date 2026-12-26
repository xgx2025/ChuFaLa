# 出发啦 Chufala

一个围绕「找目的地、做行程、订酒店」展开的全栈旅行项目。它将景点与酒店浏览、AI 行程规划、旅行问答和酒店预订放在同一条用户路径中，也把异步任务、缓存、库存、支付这些真实业务问题落到了代码里。

> 接入了模型、地图、OSS、邮件和支付宝沙箱等外部服务；完整运行需要准备相应服务、凭据和基础数据，详见[运行前须知](#运行前须知)。

## 可以体验什么

- **旅行规划**按城市筛选候选，缺少预报时继续规划。Python 时间表同时核对停留、交通、休息和完整开放时段。住宿按房间数和晚数估价。
- **旅行助手**支持流式对话、会话历史、关联行程提问、天气和本人订单等工具查询。可选景点资料附带来源和有效期。旅行兴趣由本人主动授权保存，可随时清除或撤回。
- **景点与酒店**：浏览、筛选和查看详情；酒店支持按入住日期选择房型、创建订单和查询订单。
- **沙箱支付**：酒店订单接入支付宝沙箱；支付结果以服务端异步通知为准，浏览器回跳只负责返回页面。

## 技术亮点

| 场景 | 设计与实现 | 代码入口 |
| --- | --- | --- |
| AI 行程规划 | Java 逐步调度候选、行程、天气、路程、酒店和预算。Python 负责选点、编排和估算，Java 按业务快照复核。按节点保存检查点，按任务编号写入唯一历史。 | [AgentService](chufala-backend/chufala-web/src/main/java/com/hope/chufala/agent/AgentService.java) |
| 长任务可观测性 | Redis 保存规划任务与事件；SSE 推送阶段进度，支持 `Last-Event-ID` 补发，并校验任务所属用户。聊天流也有独立的事件续传机制。 | [进度流管理](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/stream/PlanProgressStreamManager.java) · [聊天流管理](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/stream/ChatStreamManager.java) |
| 热点查询与分页 | 列表采用游标分页；景点首页使用 Caffeine + Redis 两级缓存，更新时通过版本切换和 Redis 通知失效；详情查询包含空值缓存、逻辑过期与异步重建。 | [景点列表缓存](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/cache/AttractionListCache.java) · [缓存工具](chufala-backend/chufala-web/src/main/java/com/hope/chufala/infra/cache/CacheClient.java) |
| 酒店库存与超时关单 | 下单在事务中按入住日期逐晚条件扣库存，任一晚不足即回滚；订单提交后投递 RabbitMQ 延迟消息，定时任务兜底。取消前查询并关闭渠道侧待支付交易，避免本地释放库存后支付仍能完成。 | [酒店订单服务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/HotelOrderServiceImpl.java) · [关单保护](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/HotelPaymentCloseGuard.java) |
| 支付回调幂等 | 校验支付宝签名、应用与收款方、订单号及金额；支付记录唯一约束与订单条件更新共同处理重复通知、超时取消与支付竞争。 | [支付服务](chufala-backend/chufala-web/src/main/java/com/hope/chufala/service/impl/AlipayServiceImpl.java) · [数据库结构](chufala-backend/db/chufala_db.sql) |

以上是代码中的设计与边界处理，不代表已经完成生产环境压测或真实支付上线。

## 系统结构

```mermaid
flowchart LR
    UI[Vue 3 / TypeScript] -->|HTTP + SSE| API[Spring Boot 3]
    API --> DB[(MySQL)]
    API --> Redis[(Redis)]
    API --> MQ[RabbitMQ]
    API --> Weather[和风天气 GeoAPI 和每日预报]
    API --> Pay[支付宝沙箱]
    API -. 管理员检索实验 .-> Milvus[(Milvus)]
    API --> Python[内部 Python 服务]
    Python --> Models[规划与聊天模型]
    Python -. 景点资料 .-> Milvus
    API --> OSS[阿里云 OSS]
```

| 层次 | 主要技术 |
| --- | --- |
| 前端 | Vue 3、TypeScript、Vite、Pinia、Vue Router、Element Plus、ECharts |
| 后端 | Java 17、Spring Boot 3.5、WebFlux、MyBatis-Plus、Python 3.12、FastAPI |
| 数据与消息 | MySQL、Redis、Caffeine、RabbitMQ，可选 Milvus 分集合存储审核资料与检索实验数据 |
| 外部能力 | 和风天气、前端地图、模型服务、支付宝沙箱、阿里云 OSS、SMTP |

> 景点资料默认关闭。Java 管理员实验接口与 Python 正式检索各用独立集合。行程规划的路程仍按直线距离估算。

```text
.
├── chufala-ai/                   内部规划、聊天服务与 v1 契约
├── chufala-frontend/             Vue 前端与可选的分享截图服务
├── chufala-backend/
│   ├── chufala-common/           通用模型、工具与异常处理
│   ├── chufala-web/              API、业务服务、AI 调度与基础设施
│   └── db/chufala_db.sql         MySQL 完整表结构
└── README.md
```

## 运行前须知

1. 准备 **JDK 17**、**Node.js 20.19+ 或 22.12+**（见前端 `package.json`），以及 MySQL、Redis、RabbitMQ。启用景点资料或管理员检索实验时再准备 Milvus。RabbitMQ 的酒店订单延迟交换机依赖 delayed-message 插件和 `/chufala` virtual host。
2. 使用 [完整表结构](chufala-backend/db/chufala_db.sql) 初始化一个**新建的空** `chufala_db` 数据库。该文件包含 `DROP TABLE IF EXISTS`，会删除目标库中同名表及其数据，不能直接用于升级已有业务数据库。结构文件不包含演示数据，体验景点与酒店功能还需自行导入业务数据。
3. 准备所需第三方服务的账号和凭据。后端配置模板引用多个环境变量，缺少必需服务或密钥时，应用可能无法启动或相应功能不可用。
4. 支付宝异步通知需要公网可访问的 `POST /alipay/notify` 地址；本地浏览器回跳不能替代异步通知。

### 本地启动

先在仓库根目录创建并初始化 MySQL 8 数据库（将 `YOUR_USER` 替换为本地账号，两条命令都会提示输入密码）：

```bash
mysql -u YOUR_USER -p -e "CREATE DATABASE chufala_db CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci"
mysql -u YOUR_USER -p chufala_db -e "source chufala-backend/db/chufala_db.sql"
```

再复制配置模板：

```bash
cp chufala-backend/chufala-web/src/main/resources/application.yml.example chufala-backend/chufala-web/src/main/resources/application.yml
cp chufala-backend/chufala-common/src/main/resources/application.yml.example chufala-backend/chufala-common/src/main/resources/application.yml
cp chufala-frontend/.env.example chufala-frontend/.env.development
```

按本地服务地址修改上述副本并设置环境变量。PowerShell 也可使用 `cp`（`Copy-Item` 的别名）。这些真实配置文件不会被 Git 跟踪。主要配置项如下：

| 类别 | 环境变量 |
| --- | --- |
| 数据与消息 | `MYSQL_USERNAME`、`MYSQL_PASSWORD`、`RABBITMQ_USERNAME`、`RABBITMQ_PASSWORD`、`DRUID_USERNAME`、`DRUID_PASSWORD` |
| Java 内部调用与工具 | `AI_INTERNAL_URL`、`AI_INTERNAL_TOKEN`、`AI_CHAT_ORDER_TOOLS_ENABLED`、可选[和风天气配置](#和风天气) |
| 管理员检索实验 | 仅启用实验时在 Java 配置 `AI_DASHSCOPE_API_KEY` 与 `rag.milvus` |
| 支付 | `ALIPAY_APP_ID`、`ALIPAY_SELLER_ID`、`ALIPAY_MERCHANT_PRIVATE_KEY`、`ALIPAY_PUBLIC_KEY`、`ALIPAY_NOTIFY_URL`、`ALIPAY_RETURN_URL`、`ALIPAY_FRONTEND_RETURN_URL` |
| 其他 | `ALIYUN_OSS_ACCESS_KEY_ID`、`ALIYUN_OSS_ACCESS_KEY_SECRET`、`SMTP_USER`、`SMTP_PASSWORD`、`JWT_ACCESS_TOKEN_SECRET`、`JWT_REFRESH_TOKEN_SECRET`、`PRICE_SIGN_SECRET_KEY` |

前端地图变量位于 `.env.development`：`VITE_BAIDU_MAP_AK`、`VITE_AMAP_API_KEY`、`VITE_AMAP_SERVICE_KEY`、`VITE_AMAP_SECURITY_CODE`。`VITE_*` 值会进入浏览器产物，务必在地图平台配置域名或 Referer 白名单。行程和聊天的天气由 Java 查询，密钥只配置在后端。

启动后端（Windows 使用 `mvnw.cmd`，macOS/Linux 使用 `./mvnw`）：

```bash
cd chufala-backend
./mvnw -pl chufala-web -am package
java -jar chufala-web/target/chufala-web-0.0.1-SNAPSHOT.jar
```

上述本地构建可能把资源目录中的配置副本打进 JAR。制作可分发制品时请从干净源码构建，检查包内仅含模板，并在启动时通过外置配置和环境变量提供运行参数。

另开终端启动前端：

```bash
cd chufala-frontend
npm ci
npm run dev
```

默认前端地址为 `http://localhost:8881`，`/api` 代理到后端 `http://localhost:9010`。本地 HTTPS 需要另行配置，参见[证书说明](chufala-frontend/HTTPS_CERT_GUIDE.md)。前端的分享截图服务位于 [`chufala-frontend/server`](chufala-frontend/server)，需要时单独安装依赖并运行 `node index.js`（默认端口 `3000`）。

### 和风天气

在[和风天气控制台](https://console.qweather.com/)的设置中查看[专属 API Host](https://dev.qweather.com/docs/configuration/api-host/)。将主机名填入 Java 环境变量 `QWEATHER_HOST`，不含协议和路径。创建凭据时启用 [GeoAPI 城市搜索](https://dev.qweather.com/docs/api/geoapi/city-lookup/)和[每日天气预报](https://dev.qweather.com/docs/api/weather/weather-daily-forecast/)。参见[配置模板](chufala-backend/chufala-web/src/main/resources/application.yml.example)和[身份认证文档](https://dev.qweather.com/docs/configuration/authentication/)。

**JWT 认证**。已有 Ed25519 密钥对可直接使用。首次配置时，在仓库外新建一个仅运行账号可访问的空目录，在其中执行以下命令。避免覆盖已有密钥。

```bash
openssl genpkey -algorithm ED25519 -out qweather-private.pem
openssl pkey -in qweather-private.pem -pubout -out qweather-public.pem
```

在控制台选择 JSON Web Token，粘贴 `qweather-public.pem` 完整内容并保存。私钥留在服务器。配置 Java 进程的环境变量，保持 `QWEATHER_API_KEY` 为空。

| 变量 | 内容 |
| --- | --- |
| `QWEATHER_DEVELOPER_ID` | 设置中的开发者 ID |
| `QWEATHER_PROJECT_ID` | 项目 ID |
| `QWEATHER_KEY_ID` | 创建公钥凭据后显示的凭据 ID |
| `QWEATHER_PRIVATE_KEY_PATH` | PKCS#8 格式的 `qweather-private.pem` 绝对路径 |

**API KEY 认证**。也可以只设置 `QWEATHER_HOST` 和 `QWEATHER_API_KEY`，清空 JWT 的四个变量。两种方式均由 Java 在请求头中完成认证，勿把凭据写入前端或提交到 Git。

从旧版本升级时，先更新 Python 服务，再重启 Java 并更新前端。现有配置只需合并模板中的 `qweather` 段，可移除旧的后端 `amap.api-key`。前端地图配置保持不变。无需改表。

- `QWEATHER_DAYS` 默认为 7，可设为 1 至 30，按目的地当地日期匹配。聊天最多展示最近 7 天。Java 实例缓存城市坐标 24 小时、有效预报 15 分钟，失败不缓存。超出预报期、未配置或上游不可用时，保留“暂无预报”且不补造气温。
- 验证时生成一份从今天开始的张家界行程，检查每日天气、最低至最高气温和来源。也可以在“规划历史”中打开本人的行程，点击“刷新天气”。刷新只更新当前页面中有预报的日期，可能命中缓存。行程版本、分享页及导出图片仍使用保存时的快照。
- 若没有预报，检查 Java 日志中的和风天气错误类型和 HTTP 状态。核对主机名、凭据权限、系统时间、私钥路径和行程日期。页面按[归因要求](https://dev.qweather.com/docs/terms/attribution/)展示来源。

### 启用行程规划和聊天

1. 已有库按[增量升级说明](chufala-backend/REGRESSION.md#数据库升级)核对报价、行程版本和偏好表。M7 沿用 M6 表结构。
2. 按 [Python 服务说明](chufala-ai/README.md)使用 Python 3.12、uv 和锁文件启动内部服务。模型地址和密钥由 Python 进程读取。Java 使用 `AI_INTERNAL_URL`（默认 `http://127.0.0.1:8010`），两端注入相同的 `AI_INTERNAL_TOKEN`。浏览器只访问 Java。
3. 检查 `/live` 和 `/ready`。后者只表示规划配置和客户端已初始化，聊天上游需单独验证。服务缺失时新 AI 请求会失败，保留历史和独立业务入口。
4. 生成时间表后，在旅行顾问或引用行程的浮窗输入“第二天下雨，只换上午的室外景点”。核对差异并确认后才保存新版，撤销会另存版本。调整不修改酒店订单。

`AI_CHAT_ORDER_TOOLS_ENABLED=false` 并重启 Java 可关闭新回复的本人订单查询和报价准备，已有卡片仍可独立确认。升级时移除旧引擎、账号和比例配置。旧工作流只由匹配的兼容服务完成，见 [M7 兼容与回退](chufala-backend/M7.md)。

默认使用一个 Python 进程。需要多进程时，Java 可用 `AI_INTERNAL_ENDPOINTS` 指定独立地址，池内各 Python 进程设置 `AI_REQUIRE_OWNER=true`。配置示例、回传与停止规则见 [Python 进程绑定](chufala-ai/README.md#多进程配置)，跨端复验与限制见 [M7 巩固验收记录](chufala-backend/M7_STABILIZATION.md)。

### 可选景点资料和长期偏好

- 旅行顾问和浮窗均可输入“查资料 杭州雷峰塔历史”。按[知识库说明](chufala-ai/README.md#可选的景点资料)配置审核清单和 Milvus 后，可查历史沿革、建筑特色、参观礼仪和无障碍设施。需要自行提供可靠资料。实时天气、价格、余房和本人订单使用业务工具。
- 在行程定制页打开“长期偏好”，单独选择标签并授权。清空上方本次兴趣后可勾选“本次使用已保存标签”，也可在未关联行程的文字聊天中发送“按我的偏好推荐景点”。清除标签保留授权，撤回授权删除整条设置。已经提交的行程和会话仍保留。详见 [M5 使用及验证范围](chufala-backend/M5.md)。

### 验证与测试

```bash
cd chufala-frontend
npm test
npm run build
```

```bash
cd chufala-backend
./mvnw -pl chufala-web -am test
```

后端默认回归覆盖行程约束、流式重放、缓存、游标分页、酒店库存和支付回调。详见 [Java 后端接口、增量迁移和隔离测试](chufala-backend/REGRESSION.md)。前后端共用[杭州三日游离线样例](chufala-backend/M0.md)，前端测试需保留仓库中的后端测试资源目录。

## 酒店订单与支付边界

- 逐日库存以 `room_daily_stock` 为准，`room.stock` 仅表示房型基准房量。创建订单时整笔预订处于一个事务；支付只允许“待支付 → 已支付”，取消只允许“待支付 → 已取消”，成功取消后才回补库存。
- 延迟消息负责触发约 30 分钟后的超时处理，定时任务每分钟扫描兜底。**释放库存之前必须确认支付宝交易已关闭或不会再被支付**；渠道状态不确定时保留库存，等待重试或人工核查。
- 支付页面显示成功或浏览器回到网站，都不等于后端已经收到异步通知。排查时先检查通知地址、回调日志和渠道交易状态；已付款但本地仍待支付的订单应先对账，避免让用户重复付款。
- 网页提交同一签名报价可以找回原订单。旅行顾问和浮窗助手会展示服务端生成的酒店报价。登录用户核对后点击“确认预订”才会创建待支付订单。确认响应丢失时可在原卡片上重试。
- 已取消但确认付款的订单进入 `REFUND_REQUIRED`。沙箱退款任务默认关闭。开启后按退款单号查证，只有金额、订单号和流水均匹配才更新为 `REFUNDED`。

## 当前限制与后续方向

- 补齐演示数据、容器编排和一键启动流程，降低复现门槛。
- 完善生产环境退款审核和渠道账单对账。
- 增加端到端验证与压测数据，量化缓存、分页和 SSE 在并发场景下的效果。
- 若计划按开源许可证对外发布，需要另行添加 `LICENSE` 并明确使用范围。

欢迎通过 Issue 讨论设计、复现问题与改进建议。提交代码前请运行相关构建或测试，并确保配置模板和实际代码同步更新；不要提交密钥、私钥或真实账号密码。
