# 前端开发

以下路径和命令相对于 `chufala-frontend/`。页面在 `src/views/`，共享组件在 `src/components/`，Pinia 状态在 `src/stores/`。

## 接口与交互

- 普通 API 放在 `src/api/`，复用 `src/utils/request.ts` 的鉴权、令牌刷新和响应处理。它已设置 `/api` 前缀，Vite 代理转发时会去掉此前缀。
- 流式请求使用带鉴权的 fetch。行程进度看 `src/utils/authSse.ts`，聊天看 `src/utils/chatStream.ts`。改聊天事件时同时检查 `Guide.vue` 和 `SmartAssistant.vue`，验证重连后内容无遗漏、无重复。
- 支付回跳后向服务端查询订单状态。回跳参数不能作为支付成功的依据。

## 验证

- 使用符合 `package.json` 中 `engines` 的 Node.js。首次安装用 `npm ci`，开发用 `npm run dev`。快速检查用 `npm run type-check`，交付前运行 `npm run build`，已包含类型检查和 Vite 打包。
- 页面改动在桌面和窄屏实际操作受影响流程，按场景检查加载、空数据、失败和重试。说明使用的模拟数据或未能联调的接口。
- 分享截图服务有独立的 `server/package.json`。改到该服务时单独验证，前端构建不覆盖它。
