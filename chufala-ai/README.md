# 出发啦内部景点选择服务

M1 只验证一次结构化模型调用。服务只面向 Java，输入是候选快照和旅行约束。无业务数据库、Redis 或浏览器入口。Java 继续负责用户权限、候选筛选、开放时段复核、历史保存和事件发布。

## 运行

在本目录使用 Python 3.12 和 uv。参考 [.env.example](.env.example) 在进程环境设置变量，默认不自动读文件。给 Java 和 Python 设置相同的不含空格的随机可见 ASCII 凭证 `AI_INTERNAL_TOKEN`。单独为 Python 配置 `DEEPSEEK_API_KEY` 和 `AI_SELECTION_MODEL=deepseek-flash`。仅允许这一规划模型，未配置时就绪检查失败。密钥仅从运行环境注入。

```sh
uv sync --frozen
uv run uvicorn chufala_ai.main:app --host 127.0.0.1 --port 8010 --no-access-log
```

也可在本目录执行 `docker build -t chufala-ai:m1 .`，运行时通过环境变量注入上述配置，只在内部网络开放 8010。跨主机使用受保护的服务网络和 TLS。勿开启 SDK 调试或请求正文日志。

- `GET /live` 检查进程。`GET /ready` 检查本地配置和客户端初始化，不消耗模型额度，不保证上游账号可用。
- `POST /internal/v1/plans/select-attractions` 使用 Bearer 服务凭证。参见 [OpenAPI](openapi-v1.json)、[请求](evaluations/v1/request.json) 和 [响应](evaluations/v1/response.json)。业务编号为字符串，日期为日历日，金额为整数分。缺价为 null，零价为 0。响应中的用量来自上游，未知为 null。
- 内部认证失败返回 401，输入错误 422，配置缺失 503，模型拒绝或输出不合法 502，超时 504。模型只请求一次，总期限 55 秒。上游响应的模型标识必须与获准的 `deepseek-flash` 完全一致。可选提示按位置补空字符串。禁止把模型输出直接当作正式行程。

## 离线验证

保留同一仓库的 [M0 合成数据](../chufala-backend/chufala-web/src/test/resources/m0/)。测试使用 HTTPX 模拟模型提供方，执行实际 SDK 和结构化校验，不需真实凭据。变更协议后执行 `uv run python -m chufala_ai.api.export` 并核对变更。

```sh
uv sync --frozen
uv run ruff check .
uv run pyright
uv run pytest
```

使用 JDK 21 和 Maven 执行 `uv run python tests/replay.py` 做 [杭州七组跨语言回放](../chufala-backend/M1.md)。如已缓存 Maven 依赖，追加 `-o`。脚本只在本机临时端口启动 FastAPI，随后执行 Java 规划入口测试，结束时关闭服务。模拟模型只存在于测试脚本中，不接受业务请求切换模拟场景。
