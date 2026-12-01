# 能力矩阵

本文列出 AI Assistant SDK `1.0.1` 当前交付的能力。接入方式见 [快速开始](./guide/quick-start)，接口以 [REST API 参考](./api/reference) 和当前 Controller 为准。

## 状态定义

| 状态 | 含义 |
| --- | --- |
| `stable` | 已有实现与自动化测试的公共能力；真实供应商和宿主环境仍需集成验证。 |
| `experimental` | 已有实现，需显式配置并按实际宿主环境验证。 |
| `mock-only` | 用于零密钥演示和确定性测试，输出会明确标识为 Demo。 |

## 后端与客户端

| 能力 | 状态 | 已实现范围与限制 | 主要证据 |
| --- | --- | --- | --- |
| Spring Boot Starter | `stable` | Java 21、Spring Boot 3；自动装配 REST、SSE、安全过滤器和可替换存储。 | `AiAssistantAutoConfigurationTest`、`StarterDemoIntegrationTest` |
| 独立服务 | `stable` | 与 Starter 使用同一实现，提供核心对话、文件、会话、健康和运行状态端点。 | 独立服务烟测、`StarterDemoIntegrationTest` |
| Java Client | `stable` | 同步聊天、SSE、认证头、租户头、超时和结构化错误。 | `AiAssistantClientTest` |
| 模型调用 | `stable` | 服务端 OpenAI 兼容调用；界面配置的连接可经后端转发，支持 OpenAI 兼容、Anthropic 和 Gemini 协议。 | `OpenAiCompatibleChatClientTest`、`DirectUpstreamRelayClientTest` |
| Function Calling | `stable` | `ToolDefinition` Bean 注册、多轮调用、参数校验、最大轮次及结果回灌；业务权限由宿主执行。 | `ToolCallingLoopTest`、`StreamingToolCallingLoopTest` |
| 文件摘要、问答与翻译 | `stable` | 17 种文档扩展名，10MB 上限，PDF/Office 签名校验与文本提取；格式列表见 REST 参考。 | `FileUploadControllerTest`、`FileUploadIntegrationTest`、`FileParserServiceTest` |
| 链接上下文与预览 | `stable` | HTTP 页面正文、标题及图片预览，受 SSRF、超时和大小限制。 | `UrlFetchServicePreviewTest`、`UrlFetchSafetyTest` |
| 联网搜索 | `experimental` | DuckDuckGo 或 Tavily 搜索结果作为对话上下文；受外部服务可用性影响。 | `UrlFetchServiceWebSearchTest` |
| 请求与安全基线 | `stable` | 访问令牌、租户上下文、CORS、限流、PII 遮罩、注入告警、request id 与结构化错误。 | 安全与过滤器测试、`SECURITY.md` |
| 会话与存储 | `stable` | 会话 CRUD、对话记忆、Token 用量；内存默认实现及可选 Redis/JDBC 存储。 | 会话、记忆和存储测试 |
| 可观测性 | `stable` | 健康、统计、运行时摘要；可选 OpenAPI、Tracing 和结构化日志支持包。 | `RuntimeConfigControllerTest`、支持包测试 |

## 前端与演示

| 能力 | 状态 | 已实现范围与限制 | 主要证据 |
| --- | --- | --- | --- |
| Vue 3 插件与 Composable | `stable` | 桌面对话、SSE、停止生成、错误反馈、会话切换、主题及输入历史。 | `AiAssistant.spec.ts`、相关组件与 Composable 测试 |
| 桌面窗口与设置 | `stable` | 拖动、调整尺寸、全屏/恢复、侧边隐藏；设置默认显示外观，模型配置入口位于“更多操作”。 | Header/Settings 测试、桌面浏览器点测 |
| 文档与图片附件 | `stable` | 统一附件入口；文档经后端解析，图片走对话请求；图片理解取决于所选模型。 | 上传测试、图片附件测试、桌面浏览器点测 |
| 浏览器直连 | `experimental` | OpenAI 兼容、Anthropic、Gemini 协议；可读取 12 种文本格式，受供应商 CORS 限制；PDF/Office 使用后端转发。 | `directOpenAi.spec.ts` |
| 表单自动填充 | `experimental` | 本地解析键值对、字段匹配、确认预览与填入，需宿主显式开启。 | 表单解析、匹配和填入测试 |
| 页面上下文 | `stable` | 从宿主指定 DOM 区块采集正文，按配置限制长度后随请求发送。 | 页面上下文测试 |
| Web Component | `stable` | `<ai-assistant>` 复用 Vue 组件和 REST/SSE 请求契约。 | 包导出检查、Web Component 浏览器测试 |
| Playground | `stable` | 桌面对话与表单填充演示。 | Playground 测试、桌面浏览器验收 |
| Demo Provider | `mock-only` | 本地确定性回复，不访问外部模型；用于验证 HTTP/SSE 和界面流程。 | `DemoChatCompletionClientTest`、零密钥烟测 |

## 使用边界

- Demo 用于流程验证，真实模型需要可达的供应商端点、模型和密钥。
- 稳定性以当前实现范围为限；宿主仍需验证供应商协议、权限和实际运行环境。
- `X-Tenant-Id` 建立请求级租户上下文，用户登录和资源所有权由宿主或网关处理。
