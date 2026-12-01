# 当前系统架构

SDK 提供 Starter 集成和独立服务两条路径，两者复用同一套 HTTP/SSE Controller 与模型调用服务。

```mermaid
flowchart LR
    host[宿主页面 / Playground] --> ui[Vue 组件 / Web Component]
    client[Java Client] --> api[HTTP / SSE Controller]
    ui --> api
    api --> llm[LlmService / 上游转发]
    api --> parser[FileParserService]
    parser --> llm
    llm --> upstream[模型供应商]
    llm --> tools[ToolRegistry / 工具执行循环]
    llm --> memory[ConversationMemoryProvider]
    api --> sessions[SessionStore]
    api --> stats[UsageStats / 运行时摘要]
```

## 请求入口

| Controller | 当前职责 |
| --- | --- |
| `AiAssistantController` | `/chat`、`/stream`、`/health`、`/models`、`/models/discover`、`/url-preview`。 |
| `SseStreamController` | `/sse` 标准事件流。 |
| `FileUploadController` | 文件摘要、问答和翻译。 |
| `SessionController` | 会话创建、读取、更新和删除。 |
| `RuntimeConfigController` | 脱敏的运行状态摘要。 |
| `StatsController` | 调用和错误统计。 |

鉴权、租户、request id、限流和 CORS 在过滤器与 Web 配置中处理。接口详情见 [API 概览](../api/)。

## 模型与上下文

`LlmService` 组装模型请求，调用同步或流式执行器。工具调用由 `ToolCallingLoop` / `StreamingToolCallingLoop` 执行，工具通过 `ToolDefinition` Bean 注册。页面正文、链接抓取、联网搜索与对话记忆按实际请求和配置加入上下文。

界面配置的供应商连接经 `UpstreamConfigResolver` 校验后交给 `DirectUpstreamRelayClient`；配置保存在浏览器。服务端统一模型则从 `AiAssistantProperties` 解析连接参数。

## 自动装配

主入口 `AiAssistantAutoConfiguration` 导入 LLM、Web、安全、存储、可观测性与多副本检查配置。宿主可通过条件 Bean 覆盖模型客户端、工具、会话存储和记忆存储。

OpenAPI、Tracing 和结构化日志桥接由 `ai-assistant-observability-support` 提供。存储与依赖边界见 [后端架构维护说明](./backend-architecture)、[依赖足迹](./dependency-footprint) 与 [多副本部署](./multi-replica-runbook)。
