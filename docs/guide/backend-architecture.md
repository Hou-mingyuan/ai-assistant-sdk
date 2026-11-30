# 后端架构维护说明

本页面向维护者，列出 `ai-assistant-server` 当前存在的包及扩展点。

## 总体分层

```text
controller -> service / service.llm
           -> tool / routing / memory / spi
           -> config / security / stats / observability / resilience
           -> model / event / audit / util
```

## 包职责

| 包 | 当前职责 |
| --- | --- |
| `controller` | HTTP/SSE 协议、请求校验、状态码与响应 DTO。 |
| `service` | 对话、文件解析、链接抓取、搜索、会话和用量相关编排。 |
| `service.llm` | 模型请求、同步/流式执行、上游转发、工具调用循环。 |
| `autoconfigure` | 条件 Bean 注册与 Starter 自动装配。 |
| `config` | 配置属性、鉴权、CORS、限流、租户、request id 与部署检查。 |
| `model` | 请求、响应、会话和模型能力 DTO。 |
| `tool` | `ToolDefinition`、`ToolRegistry`。 |
| `routing` | 模型路由和降级选择。 |
| `memory` / `spi` | 对话记忆、会话相关扩展接口和存储实现。 |
| `security` | SSRF、PII 与提示词注入防护、租户令牌和宿主授权接口。 |
| `stats` | 调用统计、Token 用量与配额。 |
| `observability` / `resilience` | 指标、健康与稳定性支持。 |
| `event` / `audit` | 事件发布与审计记录。 |
| `i18n` / `util` / `aot` | 国际化、通用工具与运行时提示。 |

## 扩展方式

- 模型客户端：提供 `ChatCompletionClient` Bean。
- 工具：实现 `ToolDefinition`，在工具内部校验参数与业务权限。
- 会话：替换 `SessionStore`。
- 记忆：实现 `ConversationMemoryProvider`。
- Token 用量：替换 `TokenUsageTracker`。
- 请求拦截：实现 `ChatInterceptor`。

新增接口应由 Controller 处理协议，复杂流程放入服务；供应商 HTTP 细节集中在 `service.llm`，文件解析集中在 `FileParserService`。

## 维护检查

- 新配置项同步属性默认值、独立服务映射与 [配置说明](./configuration)。
- 宿主可替换的实现使用条件 Bean。
- 新接口同步 [API 概览](../api/) 和静态 OpenAPI 契约。
- 扩展点同时提供最小示例与相关验证，能力边界同步 [能力矩阵](../CAPABILITY-MATRIX)。
