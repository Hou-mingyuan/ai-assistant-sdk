# 核心调用时序

## 对话与流式输出

```mermaid
sequenceDiagram
    participant UI as Vue / Java Client
    participant API as Controller / Filters
    participant LLM as LlmService
    participant Upstream as 模型供应商
    UI->>API: POST /chat 或 /stream
    API->>API: 鉴权、限流、校验请求
    API->>LLM: 对话与上下文
    LLM->>LLM: 组装提示词、历史与工具
    LLM->>Upstream: 模型请求
    Upstream-->>LLM: 完整回复或流式增量
    LLM-->>API: 文本 / 流
    API-->>UI: JSON 或 SSE
```

上下文可包含宿主 DOM 文本、链接正文、搜索结果与对话记忆，具体取决于请求和配置。同步与流式路径都使用现有的工具调用循环；工具结果可回灌给模型，直到完成回复或达到最大轮次。

## 文档问答

```mermaid
sequenceDiagram
    participant UI as 附件输入框
    participant API as FileUploadController
    participant Parser as FileParserService
    participant LLM as LlmService
    UI->>API: multipart 文件 + 可选 question
    API->>API: 校验大小、扩展名和 MIME
    API->>Parser: 提取文本
    Parser->>Parser: 文本读取 / PDFBox / POI
    Parser-->>API: 提取后的内容
    API->>LLM: 文件内容与问题 / 摘要指令
    LLM-->>API: 回复
    API-->>UI: ChatResponse
```

格式、签名校验和字符限制见 [REST API 参考](../api/reference)。

## 错误处理

| 条件 | 客户端处理 |
| --- | --- |
| 鉴权失败 | 检查 `X-AI-Token` 与服务配置。 |
| 请求超限或文件不合法 | 展示错误，调整输入后重试。 |
| 配额、限流或上游不可用 | 展示服务返回的结构化错误。 |
| 用户停止生成 | 取消当前流式请求。 |

宿主可通过 `error` 事件或 `onAssistantError` 记录错误，具体错误码见 [Chat API](../api/chat)。
