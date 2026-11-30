# API 概览

默认接口前缀为 `/ai-assistant`，可通过 `ai-assistant.context-path` 调整。以下分组对应当前注册的 Controller。

## 对话与模型

- `POST /ai-assistant/chat` — 同步对话、翻译或摘要。
- `POST /ai-assistant/stream` — 文本增量 SSE，官方组件和 Java Client 使用此接口。
- `POST /ai-assistant/sse` — 带事件类型的 SSE。
- `GET /ai-assistant/models` — 服务端模型列表。
- `POST /ai-assistant/models/discover` — 按客户端供应商连接查询模型列表。

## 文档与链接

- `POST /ai-assistant/file/summarize` — 上传文档，生成摘要或回答 `question`。
- `POST /ai-assistant/file/translate` — 上传文档并翻译。
- `GET /ai-assistant/url-preview` — 获取 HTTP 链接预览。

## 会话

- `GET /ai-assistant/sessions` — 列出当前用户会话。
- `POST /ai-assistant/sessions` — 创建会话。
- `GET /ai-assistant/sessions/{id}` — 读取会话。
- `PUT /ai-assistant/sessions/{id}` — 保存会话。
- `DELETE /ai-assistant/sessions/{id}` — 删除会话。

## 运行状态

- `GET /ai-assistant/health` — 轻量健康检查。
- `GET /ai-assistant/runtime/config` — 不含密钥的运行时摘要。
- `GET /ai-assistant/stats` — 调用和错误统计。

请求参数、认证与示例见 [REST API 参考](./reference)；聊天响应与错误说明见 [Chat API](./chat)。
