# 前端连接独立服务

独立服务模式下，前端不需要再依赖业务后端集成 Starter，只要把助手组件的 `baseUrl` 指向独立服务即可。

如果你需要事件监听、代码块 IDE 按钮或 Web Component 的更多交互示例，请继续查看：[前端集成配方](./frontend-recipes)。

## 1. 服务端先准备好

本地 Docker 服务默认地址：

```text
http://localhost:8080/ai-assistant
```

生产环境建议至少配置：

```text
AI_ASSISTANT_ACCESS_TOKEN=change-me
AI_ASSISTANT_ALLOWED_ORIGINS=https://your-frontend.example.com
AI_ASSISTANT_RATE_LIMIT=60
SPRING_PROFILES_ACTIVE=prod
```

模型在助手界面设置中填写供应商、Base URL、API Key 和模型，点击「保存并应用」即可使用。有 `baseUrl` 时默认经独立服务转发，无需额外开关，也无需填写后台模型环境变量。仅在后端需要提供统一模型时，才配置可选的 `AI_ASSISTANT_PROVIDER`、`AI_ASSISTANT_API_KEY`、`AI_ASSISTANT_BASE_URL` 和 `AI_ASSISTANT_MODEL`。

界面模型连接保存在当前浏览器；更换浏览器或清除本地存储后需要重新配置。模型 API Key 与用于访问独立服务的 `accessToken` 分别配置。

如果前端本地开发地址是 `http://localhost:5173`，需要把它加入 `AI_ASSISTANT_ALLOWED_ORIGINS`。

## 2. Vue 3 插件接入

```ts
import { createApp } from 'vue'
import App from './App.vue'
import AiAssistant from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'

createApp(App)
  .use(AiAssistant, {
    baseUrl: 'http://localhost:8080/ai-assistant',
    accessToken: 'change-me',
    locale: 'zh',
    theme: 'light',
    autoMountToBody: true,
  })
  .mount('#app')
```

如果使用 `autoMountToBody: true`，不需要再在模板里写 `<AiAssistant />`，否则会出现两个悬浮球。

## 3. 用环境变量区分本地和生产

Vite 项目可以使用：

```text
VITE_AI_ASSISTANT_BASE_URL=http://localhost:8080/ai-assistant
VITE_AI_ASSISTANT_ACCESS_TOKEN=change-me
```

如果使用 Vite 本地代理，可以留空 `VITE_AI_ASSISTANT_BASE_URL`，让组件继续请求同源 `/ai-assistant`。

代码里读取：

```ts
const assistantBaseUrl = import.meta.env.VITE_AI_ASSISTANT_BASE_URL || '/ai-assistant'
const assistantAccessToken = import.meta.env.VITE_AI_ASSISTANT_ACCESS_TOKEN || undefined

app.use(AiAssistant, {
  baseUrl: assistantBaseUrl,
  accessToken: assistantAccessToken,
})
```

生产环境不建议把长期固定的高权限 Token 写死到公开前端包里。更安全的做法是由业务后端或网关签发短期 Token，再传给前端组件。

升级提示：组件的普通后端 API 请求携带 `X-AI-Token` 或 `X-AI-Upstream-Key` 时，不再自动跟随 HTTP 跳转，识别到跳转时也不会改走 WebSocket。请把 `baseUrl` 指向最终 API 地址（包括正确的协议、域名和路径），不要依赖 HTTP→HTTPS、路径补齐或登录页面跳转。Vite 或网关在服务端直接转发、浏览器不收到 3xx 的用法不受影响；不带上述两种显式凭据的普通 API 请求保持原行为。

## 4. Web Component 接入

Web Component 适合 Vue 以外的页面或低代码平台。原生 HTML 不需要宿主先安装或加载 Vue。

把[从源码构建](./quick-start)得到的 `ai-assistant-ui/dist/`（或同一个本地 `.tgz` 解包后的 `package/dist/`）完整映射到站点的 `/assets/ai-assistant/`。保留原来的文件名和相对位置：浏览器会从入口旁边加载同一份产物里的 JS 分块。仅复制 `ai-assistant-wc.mjs` 不能启动组件。

请通过 HTTP(S) 静态服务打开页面，而不是 `file://`。`.mjs`、`.js` 应返回 JavaScript 类型，`style.css` 应返回 `text/css`。下面假设网关把同源 `/ai-assistant` 直接转发到独立服务；如果前后端不同源，改成最终 API 地址，并让后端允许当前前端源。`change-me` 是本地示例值，生产环境应由宿主传入短期访问令牌，不要把长期 Token 写进静态 HTML。

```html
<link rel="stylesheet" href="/assets/ai-assistant/style.css">
<script type="module" src="/assets/ai-assistant/ai-assistant-wc.mjs"></script>

<ai-assistant
  base-url="/ai-assistant"
  access-token="change-me"
  locale="zh"
  theme="light">
</ai-assistant>
```

等价属性：

| 属性 | 说明 |
|------|------|
| `base-url` / `endpoint` | 独立服务地址 |
| `access-token` / `token` | 对应服务端 `AI_ASSISTANT_ACCESS_TOKEN` |
| `locale` | `zh`、`en`、`ja`、`ko` |
| `theme` | `light`、`dark`、`auto` |
| `show-model-picker` | 是否显示模型选择器 |

## 5. 本地开发代理

如果不想在浏览器里直接跨域访问 `localhost:8080`，可以在 Vite 里代理到独立服务：

```ts
// vite.config.ts
import { defineConfig, loadEnv } from 'vite'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '')
  const proxyTarget = env.VITE_AI_ASSISTANT_PROXY_TARGET || 'http://localhost:8080'

  return {
    server: {
      proxy: {
        '/ai-assistant': {
          target: proxyTarget,
          changeOrigin: true,
        },
      },
    },
  }
})
```

对应 `.env`：

```text
VITE_AI_ASSISTANT_BASE_URL=
VITE_AI_ASSISTANT_ACCESS_TOKEN=change-me
VITE_AI_ASSISTANT_PROXY_TARGET=http://localhost:8080
```

如果本机 `8080` 已被其它服务占用，可以把 `VITE_AI_ASSISTANT_PROXY_TARGET` 改成实际后端端口，例如 `http://localhost:18080`。

然后前端配置：

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  accessToken: 'change-me',
})
```

这种方式下浏览器请求同源路径，跨域问题由 Vite 开发服务器代理处理。

## 6. 生产反向代理接入

生产环境更推荐让浏览器访问同源路径，再由 Nginx、Caddy、Ingress 或 API Gateway
转发到独立服务：

```text
https://app.example.com/ai-assistant  ->  http://ai-assistant:8080/ai-assistant
```

前端配置保持为相对路径：

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  accessToken: shortLivedToken,
})
```

这种方式的优点是部署迁移时前端不用关心容器内地址，也可以减少跨域配置面。
代理层如果已经做了统一鉴权，仍建议保留 `AI_ASSISTANT_ACCESS_TOKEN`，
把它作为服务到服务之间的二次保护。

如果前端和独立服务必须使用不同域名，则服务端至少需要配置：

```text
AI_ASSISTANT_ALLOWED_ORIGINS=https://app.example.com
AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH=false
```

## 7. 常见问题

### 请求返回 401

说明服务端配置了 `AI_ASSISTANT_ACCESS_TOKEN`，但前端没有传 `accessToken`，或者值不一致。前端最终会发送：

```http
X-AI-Token: change-me
```

### 浏览器跨域失败

检查服务端：

```text
AI_ASSISTANT_ALLOWED_ORIGINS=http://localhost:5173,https://your-frontend.example.com
```

生产环境不要使用 `*`。服务端启动时会对 `AI_ASSISTANT_ALLOWED_ORIGINS=*` 且未配置访问 Token 的组合输出风险提示。

### 修改了服务上下文路径后无法访问

如果服务端修改：

```text
AI_ASSISTANT_CONTEXT_PATH=/assistant
```

前端也要同步修改：

```ts
app.use(AiAssistant, {
  baseUrl: 'http://localhost:8080/assistant',
})
```

健康检查路径也会变为：

```text
GET http://localhost:8080/assistant/health
```
