# 前端集成配方

本页整理 Vue 组件和 Web Component 的常见接入方式。后端接口、鉴权和 CORS 先按 [配置说明](./configuration) 完成，再回到本页配置前端。

## 基础接入

### 模板中手动放置组件

适合你希望控制组件所在位置，或只在某些页面展示助手。

```ts
import { createApp } from 'vue'
import App from './App.vue'
import AiAssistant from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'

createApp(App)
  .use(AiAssistant, {
    baseUrl: '/ai-assistant',
    accessToken: 'change-me',
    locale: 'zh',
    theme: 'auto',
  })
  .mount('#app')
```

```vue
<template>
  <AiAssistant />
</template>
```

### 自动挂载到页面

适合低侵入接入，不想修改根组件模板时使用。

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  accessToken: 'change-me',
  autoMountToBody: true,
})
```

开启 `autoMountToBody` 后，不要再在模板里写 `<AiAssistant />`，否则会出现两个悬浮球。

## 常用配置配方

### 同源后端

前端和后端部署在同一个域名下时，推荐使用相对路径：

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  accessToken: window.__AI_ASSISTANT_TOKEN__,
})
```

这种方式最少触发跨域问题，也方便通过网关统一鉴权。

### 连接独立服务

如果助手后端是独立服务，`baseUrl` 指向服务公开地址：

```ts
app.use(AiAssistant, {
  baseUrl: 'https://assistant.example.com/ai-assistant',
  accessToken: shortLivedToken,
})
```

独立服务需要把前端域名加入 `AI_ASSISTANT_ALLOWED_ORIGINS`。更完整说明见 [前端连接独立服务](./frontend-standalone)。

### 主题和语言

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  locale: 'zh',
  theme: 'auto',
  primaryColor: '#6366f1',
  position: 'bottom-right',
})
```

`theme: 'auto'` 会跟随系统主题；`position` 可选 `bottom-right`、`bottom-left`、`top-right`、`top-left`。

## 事件和错误监控

组件会对外触发以下事件：

| 事件 | 触发时机 | 载荷 |
| --- | --- | --- |
| `send` | 用户发送请求时 | `{ action, text }` |
| `response` | 收到助手回复时 | `content` |
| `error` | 请求或组件内部处理失败时 | `message` |

模板中监听：

```vue
<AiAssistant
  @send="trackSend"
  @response="trackResponse"
  @error="reportError"
/>
```

也可以用 `onAssistantError` 接入统一监控。它和 `error` 事件并行，不会阻止组件展示错误提示。

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  onAssistantError(payload) {
    console.warn('[assistant]', payload.source, payload.message)
  },
})
```

## 代码块打开 IDE

传入 `openCodeInIde` 后，代码块旁会展示 IDE 按钮。组件只负责把代码和语言回传给宿主，真正打开 VS Code、Cursor 或企业内部工具的逻辑由宿主实现。

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  openCodeInIde({ code, language }) {
    console.log('open in IDE', language, code)
  },
})
```

## 会话和内存限制

浏览器侧默认只在内存中保留有限消息，避免长会话拖慢页面：

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  persistHistory: false,
  maxMessagesInMemory: 200,
  maxTotalCharsInMemory: 4_000_000,
  maxUserMessageChars: 120_000,
})
```

如果业务内容敏感，建议保持 `persistHistory: false`。如果需要浏览器本地恢复历史，再显式开启。

## 模型选择

```ts
app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  showModelPicker: true,
  selectedModelStorageKey: 'ai-assistant-selected-model',
})
```

使用界面供应商连接时，从「设置 → 更多操作 → 模型配置」添加供应商与模型并保存。使用服务端统一模型时，模型选择受后端 `allowed-models` 白名单限制；服务端默认角色可通过 `system-prompt` 配置。

## Web Component 配方

Web Component 适合 React、Vue 2、Angular、原生 HTML 或低代码平台。原生 HTML 接入时，按[静态文件接入说明](./frontend-standalone#_4-web-component-接入)，把同一份完整 `dist/` 映射到 `/assets/ai-assistant/`，同时加载样式和入口。JS 分块必须保留在入口旁，不能只复制入口文件。

```html
<link rel="stylesheet" href="/assets/ai-assistant/style.css">
<script type="module" src="/assets/ai-assistant/ai-assistant-wc.mjs"></script>

<ai-assistant
  base-url="/ai-assistant"
  access-token="change-me"
  locale="zh"
  theme="auto"
  show-model-picker="true">
</ai-assistant>
```

`change-me` 是本地示例值；生产页面由宿主传入短期访问令牌，不要写入长期 Token。

常用属性和 Vue 配置基本一一对应，只是命名从 camelCase 变成 kebab-case，例如 `baseUrl` 对应 `base-url`，`accessToken` 对应 `access-token`。

## 公开导入路径

| 用途 | 路径 |
| --- | --- |
| Vue 插件、组件与公共工具 | `@ai-assistant/vue` |
| 核心接入 | `@ai-assistant/vue/core` |
| 表单解析、匹配、填入 | `@ai-assistant/vue/form-fill` |
| Vite 集成插件 | `@ai-assistant/vue/plugin` |
| Web Component | `@ai-assistant/vue/wc` |
| 样式 | `@ai-assistant/vue/dist/style.css` |

公共工具包括 `useAiAssistant`、`useMultiSession`、`useSessionSearch`、`useMessageVirtualScroll` 和 `useFormAutoFill`。具体导出以当前入口声明和包的 `exports` 为准。

## 常见踩坑

- 出现两个悬浮球：同时开启了 `autoMountToBody`，又在模板中写了 `<AiAssistant />`。
- 请求 401：前端 `accessToken` 和后端 `access-token` 或 `AI_ASSISTANT_ACCESS_TOKEN` 不一致。
- 浏览器跨域失败：后端 `allowed-origins` 或 `AI_ASSISTANT_ALLOWED_ORIGINS` 没有包含当前页面源。
- 模型下拉看得到但切换无效：后端没有配置 `allowed-models` 白名单。
- 生产包泄漏长期 Token：不要把高权限长期 Token 直接写入公开前端包，优先由业务后端或网关签发短期 Token。
