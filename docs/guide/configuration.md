# 配置说明

AI Assistant SDK 的配置分为三层：

1. **后端 Starter 配置**：写在宿主 Spring Boot 项目的 `application.yml` 中，前缀为 `ai-assistant`。
2. **独立服务环境变量**：写在根目录 `.env` 中，由 `ai-assistant-service` 的 `application.yml` 映射成后端配置。
3. **前端组件配置**：写在 Vue 宿主项目的 `app.use(AiAssistant, options)` 中。

如果你还没有确定接入方式，请先阅读 [介绍](./index) 中的“从哪里开始”。

## 最小可用配置

### Starter 集成

模型在助手界面配置时，Starter 无需配置 `provider`、`api-key`、`base-url` 或 `model`，也无需额外启用转发开关。在设置中填写供应商连接和模型，点击「保存并应用」即可使用。有助手后端地址时，模型发现、聊天与文件处理默认经后端转发，后台不重复保存这份模型配置。

需要确定性的本地演示输出时，可以显式选择 Demo Provider：

```yaml
ai-assistant:
  provider: demo
```

该模式返回明确标识的确定性本地输出。需要由服务端提供统一模型时，才填写以下可选连接配置：

```yaml
ai-assistant:
  provider: openai
  api-key: ${AI_ASSISTANT_API_KEY}
  model: gpt-4o-mini
```

如果你使用 OpenAI 兼容网关、代理地址或私有模型服务，再显式配置 `base-url`：

```yaml
ai-assistant:
  provider: openai
  api-key: ${AI_ASSISTANT_API_KEY}
  base-url: https://your-openai-compatible-gateway.example.com/v1
  model: your-model-name
```

### 独立服务

独立服务使用根目录 `.env.example` 中的环境变量，模板默认可直接运行 Demo。真实模型同样可以在助手界面配置并保存；后台的 `AI_ASSISTANT_PROVIDER`、`AI_ASSISTANT_API_KEY`、`AI_ASSISTANT_BASE_URL` 和 `AI_ASSISTANT_MODEL` 均为可选的统一模型参数。

对外部署需要配置服务访问令牌和允许的前端来源：

```text
AI_ASSISTANT_ACCESS_TOKEN=your-client-token
AI_ASSISTANT_ALLOWED_ORIGINS=https://your-frontend.example.com
```

只有后端需要提供统一模型时，才另外填写：

```text
AI_ASSISTANT_PROVIDER=openai
AI_ASSISTANT_BASE_URL=https://api.openai.com/v1
AI_ASSISTANT_API_KEY=sk-your-key
AI_ASSISTANT_MODEL=gpt-4o-mini
```

本地启动后默认访问：

```text
http://localhost:8080/ai-assistant/health
```

### 前端组件

Vue 宿主项目中注册组件：

```ts
app.use(AiAssistant, {
  baseUrl: 'http://localhost:8080/ai-assistant',
  accessToken: 'change-me',
})
```

如果后端设置了 `access-token` 或独立服务设置了 `AI_ASSISTANT_ACCESS_TOKEN`，前端必须传入相同的 `accessToken`。组件会通过 `X-AI-Token` 请求头访问接口。

## 后端配置分层

### 后台统一模型连接（可选）与接口路径

下表的 `provider`、`api-key`、`api-keys`、`base-url` 和 `model` 只用于后台统一模型。模型在助手界面配置时无需填写这些参数；连接保存在当前浏览器，不会写回后端配置，也不要求管理令牌。

| 配置项 | 默认值 | 说明 | 建议 |
| --- | --- | --- | --- |
| `provider` | `openai`（Starter）/ `demo`（仓库 `.env.example`） | 模型供应商标识。`demo` 是明确标识的确定性本地实现。 | 使用真实供应商时可填 `openai`、`deepseek`、`qwen`、`glm`、`ollama` 等。 |
| `api-key` | 空 | 当前模型供应商的 API Key。 | 生产环境使用环境变量注入，不要写死在仓库中。 |
| `api-keys` | 空 | 多个 API Key，运行时会与 `api-key` 合并。 | 适合简单轮询或多 Key 兜底。 |
| `base-url` | 按 `provider` 推导 | OpenAI 兼容接口地址。 | 使用代理、网关、自部署模型或未知供应商时必须显式配置。 |
| `model` | 按 `provider` 推导 | 默认模型。 | 生产环境建议显式配置，避免供应商默认值变化带来行为差异。 |
| `context-path` | `/ai-assistant` | 后端接口前缀。 | 修改后前端 `baseUrl`、健康检查和反向代理路径必须同步调整。 |

### 安全相关

| 配置项 | 默认值 | 说明 | 生产建议 |
| --- | --- | --- | --- |
| `access-token` | 空 | 小助手接口访问令牌，客户端通过 `X-AI-Token` 传入。 | 必填，尤其是公网或跨系统部署。 |
| `allowed-origins` | `*` | CORS 白名单，多个来源用逗号分隔。 | 使用明确域名，不要在生产环境使用 `*`。 |
| `allow-query-token-auth` | `false` | 是否允许用 `?token=` 传令牌。 | 保持关闭，避免 Token 出现在 URL、日志和浏览器历史中。 |
| `pii-masking-enabled` | `true` | 是否启用手机号、邮箱、身份证号等敏感信息脱敏。 | 保持开启。 |
| `url-fetch-enabled` | `true` | 是否允许后端抓取用户消息里的链接正文。 | 需要链接摘要时开启；不需要外链抓取时关闭。 |
| `url-fetch-ssrf-protection` | `true` | 是否启用 SSRF 防护。 | 保持开启，不要为绕过内网访问限制而关闭。 |
| `admin-enabled` | `false` | 是否注册 `/ai-assistant/admin/*` 管理接口（前缀随 `context-path` 变化）。 | 只在受保护的内网、网关或鉴权环境中开启。 |
| `admin-token` | 空 | 独立 Admin Token；为空时回退 `access-token`。 | 生产建议独立设置，避免普通用户令牌可修改模型供应商配置。 |
| `runtime-config-secret-key` | 空 | 运行时模型 API key 持久化加密密钥。 | 为空时 key 只保存在内存；需要重启后保留 key 时设置为高强度随机值。 |
| `connector-management-enabled` | `false` | 是否允许运行时注册或卸载连接器。 | 只给可信管理端开启。 |
| `mcp-server-enabled` | `false` | 是否启用 MCP Server 端点。 | 只在确认调用方身份和权限后开启。 |

### 性能与资源限制

| 配置项 | 默认值 | 说明 | 调整建议 |
| --- | --- | --- | --- |
| `timeout-seconds` | `60` | 调用 LLM 的超时时间。 | 长文摘要或慢模型可调大，但不要无限增大。 |
| `max-tokens` | `2048` | 模型最大输出 Token。 | 按成本和结果长度调整。 |
| `temperature` | `0.7` | 模型随机性。 | 客服、知识问答等稳定场景可降低。 |
| `llm-max-retries` | `2` | 非流式请求的瞬时错误重试次数。 | 网络不稳定时保留默认；高并发场景注意重试放大流量。 |
| `rate-limit` | `0`（Starter）/ `60`（独立服务） | 每客户端每分钟限流。 | 单实例可用内置限流，多实例建议在网关或 Redis 层统一。 |
| `rate-limit-distributed` | `true` | Redis 可用时是否优先注册 `RedisRateLimitFilter`。 | 多副本场景保持默认；未接入 Redis 的独立服务请把限流前移到网关。 |
| `rate-limit-per-action` | 空 | 按 `chat`、`stream`、`export` 等动作覆盖限流。 | 对导出、上传等重操作单独设置更低配额。 |
| `chat-max-total-chars` | `300000` | 单次聊天请求总字符上限。 | 避免超长请求拖垮服务或放大模型成本。 |
| `chat-history-max-chars` | `48000` | 发送给模型的历史消息最大字符数。 | 长会话成本高时降低。 |
| `file-max-extracted-chars` | `300000` | 文件解析后注入模型的最大字符数。 | 大文件摘要场景可适度调大。 |
| `url-fetch-max-bytes` | `524288` | 链接抓取的最大响应字节数。 | 公网部署建议保持有限值。 |
| `url-fetch-timeout-seconds` | `15` | 链接抓取超时。 | 避免被慢站点拖住请求线程。 |
| `url-fetch-max-chars-injected` | `24000` | 抓取正文注入模型的最大字符数。 | 控制外链内容带来的 Token 成本。 |
| `web-search-provider` | `duckduckgo` | 聊天请求开启联网搜索时使用的搜索 provider，当前支持 `duckduckgo` 与 `tavily`。 | 生产稳定性要求高时设为 `tavily`，并配置 API Key；DuckDuckGo 仅适合作为无 Key 兜底。 |
| `web-search-api-key` | 空 | 正式搜索 provider 的 API Key，Tavily 模式必填。 | 使用环境变量或密钥系统注入，不要写入仓库。 |
| `web-search-endpoint` | 空 | 搜索 provider API 地址；Tavily 为空时默认 `https://api.tavily.com/search`。 | 只有接入代理或私有网关时需要显式配置。 |
| `web-search-max-results` | `5` | 注入模型的搜索结果数量，范围会夹紧到 1~10。 | 一般保持 5；成本敏感或回答需要更短时降低。 |

联网搜索开启后，后端会先执行搜索并把结果作为上下文注入模型。配置 `web-search-provider=tavily` 且提供 `web-search-api-key` 时优先走 Tavily；Tavily 请求失败会自动降级到 DuckDuckGo HTML 结果，避免一次外部 provider 故障直接中断对话。未配置正式 provider 时仍可临时使用 DuckDuckGo，但稳定性和可用性不适合作为生产主链路。

### 可选能力开关

| 配置项 | 默认值 | 说明 | 何时开启 |
| --- | --- | --- | --- |
| `websocket-enabled` | `false` | 启用 WebSocket 通道。 | 需要双向实时通信且前端已适配时开启。 |
| `rag-enabled` | `false` | 启用 RAG 检索增强。 | 需要知识库问答时开启，并配置嵌入模型与向量存储。 |
| `embedding-model` | 空 | 嵌入模型名称。 | 开启 RAG 后按供应商配置。 |
| `embedding-dimensions` | `1536` | 向量维度。 | 必须与嵌入模型和向量库一致。 |
| `headless-fetch-enabled` | `false` | 使用 Playwright 抓取 JS 渲染页面。 | 只有普通 HTTP 抓取无法获取正文时开启。 |
| `headless-fetch-timeout-seconds` | `30` | Headless 页面加载超时。 | JS 页面较慢时调大。 |
| `allowed-models` | 空 | 允许前端选择的模型白名单。 | 需要模型下拉切换时配置。 |
| `system-prompt` | 空 | 服务端默认系统提示词。 | 需要统一助手角色、语气或边界时配置。 |
| `allow-client-system-prompt` | `true` | 是否允许请求体覆盖系统提示词。 | 生产环境如需统一角色，可关闭。 |
| `client-system-prompt-max-chars` | `4000` | 客户端自定义系统提示词最大字符数。 | 前端开放个性化输入时保留上限。 |

### 导出与文件处理

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `export-max-messages` | `2000` | 单次导出最多消息数。 |
| `export-max-total-chars` | `2000000` | 单次导出总字符上限。 |
| `export-max-image-bytes` | `3000000` | 单张导出图片最大字节数。 |
| `export-max-image-urls` | `64` | 单次导出最多外链图片数。 |
| `export-embed-images` | `true` | 导出时是否嵌入图片。 |
| `export-pdf-unicode-font` | `classpath:/fonts/NotoSansSC_400Regular.ttf` | PDF 中文字体。 |

独立服务还会通过 Spring Boot 的 multipart 配置控制上传大小：

```text
AI_ASSISTANT_MULTIPART_MAX_FILE_SIZE=10MB
AI_ASSISTANT_MULTIPART_MAX_REQUEST_SIZE=10MB
```

## 独立服务环境变量映射

独立服务的大多数环境变量与后端配置一一对应，只是命名从 kebab-case 变成大写下划线：

| 环境变量 | 后端配置 |
| --- | --- |
| `AI_ASSISTANT_API_KEY` | `ai-assistant.api-key` |
| `AI_ASSISTANT_PROVIDER` | `ai-assistant.provider` |
| `AI_ASSISTANT_BASE_URL` | `ai-assistant.base-url` |
| `AI_ASSISTANT_MODEL` | `ai-assistant.model` |
| `AI_ASSISTANT_CONTEXT_PATH` | `ai-assistant.context-path` |
| `AI_ASSISTANT_ACCESS_TOKEN` | `ai-assistant.access-token` |
| `AI_ASSISTANT_ALLOWED_ORIGINS` | `ai-assistant.allowed-origins` |
| `AI_ASSISTANT_RATE_LIMIT` | `ai-assistant.rate-limit` |
| `AI_ASSISTANT_RATE_LIMIT_DISTRIBUTED` | `ai-assistant.rate-limit-distributed` |
| `AI_ASSISTANT_ADMIN_ENABLED` | `ai-assistant.admin-enabled` |
| `AI_ASSISTANT_ADMIN_TOKEN` | `ai-assistant.admin-token` |
| `AI_ASSISTANT_RUNTIME_CONFIG_SECRET_KEY` | `ai-assistant.runtime-config-secret-key` |
| `AI_ASSISTANT_RAG_ENABLED` | `ai-assistant.rag-enabled` |
| `AI_ASSISTANT_URL_FETCH_ENABLED` | `ai-assistant.url-fetch-enabled` |
| `AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION` | `ai-assistant.url-fetch-ssrf-protection` |
| `AI_ASSISTANT_WEB_SEARCH_PROVIDER` | `ai-assistant.web-search-provider` |
| `AI_ASSISTANT_WEB_SEARCH_API_KEY` | `ai-assistant.web-search-api-key` |
| `AI_ASSISTANT_WEB_SEARCH_ENDPOINT` | `ai-assistant.web-search-endpoint` |
| `AI_ASSISTANT_WEB_SEARCH_MAX_RESULTS` | `ai-assistant.web-search-max-results` |

完整环境变量列表以根目录 `.env.example` 为准。

## 前端配置分层

| 配置项 | 默认值 | 说明 | 建议 |
| --- | --- | --- | --- |
| `baseUrl` | `/ai-assistant` | 后端接口地址。 | 与后端 `context-path` 保持一致；跨域访问独立服务时使用完整 URL。 |
| `accessToken` | 空 | 后端访问令牌。 | 与后端 `access-token` 或 `AI_ASSISTANT_ACCESS_TOKEN` 一致。 |
| `adminToken` | 空 | 调用 `/ai-assistant/admin/runtime/model-config` 的管理令牌。 | 只在可信管理入口传入；为空时运行时模型配置请求回退 `accessToken`。 |
| `theme` | `light` | 主题，可选 `light`、`dark`、`auto`。 | 跟随宿主系统时使用 `auto`。 |
| `locale` | `en` | UI 语言。 | 中文项目通常设为 `zh`。 |
| `persistHistory` | `false` | 是否在浏览器保存对话历史。 | 涉及敏感信息时谨慎开启。 |
| `autoMountToBody` | `false` | 是否自动挂载到 `document.body`。 | 已在模板中写 `<AiAssistant />` 时不要开启。 |
| `showSystemPromptEditor` | `true` | 是否展示自定义 system prompt 编辑区。 | 生产统一角色时可关闭。 |
| `showModelPicker` | `true` | 是否展示模型选择器。 | 后端未配置 `allowed-models` 时可关闭。 |
| `maxMessagesInMemory` | `200` | 浏览器内最多保留消息条数。 | 长会话页面可降低。 |
| `maxTotalCharsInMemory` | `4000000` | 浏览器内消息总字符上限。 | 内存敏感页面可降低。 |
| `maxUserMessageChars` | `120000` | 单次用户输入最大字符数。 | 与后端 `chat-max-total-chars` 配合控制成本。 |

## 生产配置基线

模型在助手界面配置时，生产基线只需要服务访问、跨域和资源配置：

```yaml
ai-assistant:
  access-token: ${AI_ASSISTANT_ACCESS_TOKEN}
  allowed-origins: https://your-frontend.example.com
  rate-limit: 60
  rate-limit-distributed: true
  url-fetch-ssrf-protection: true
  allow-query-token-auth: false
  admin-enabled: false
```

后台统一模型才需要另外填写可选的 `provider`、`api-key`、`base-url` 和 `model`。只有启用管理接口或通过管理接口修改后台统一模型时，才设置 `admin-token`；只有后台运行时模型 API key 需要重启后保留时，才设置 `runtime-config-secret-key`。普通助手设置中的浏览器模型连接不需要这两项，也不会由它们保存。

多副本部署时，`rate-limit-distributed=true` 只有在运行时存在 Redis 客户端并配置了 Redis 连接后才会真正接管限流；否则请在 API 网关或平台层统一限流。

如果必须开放管理接口、连接器管理、MCP Server 或 Headless 抓取，请先确保调用方鉴权、网络边界、日志审计和限流策略已经就位。上线前建议再按 [生产上线清单](./production-checklist) 逐项检查。
