# REST API 参考

本页汇总常用 REST API。默认路径以前缀 `/ai-assistant` 为例；如果修改了 `ai-assistant.context-path` 或 `AI_ASSISTANT_CONTEXT_PATH`，请同步替换前缀。

配置了 `access-token` 或 `AI_ASSISTANT_ACCESS_TOKEN` 时，除健康检查外的业务接口都应携带：

```text
X-AI-Token: your-access-token
```

## 核心对话

### `POST /ai-assistant/chat`

同步调用 AI，适合服务端集成、批处理和不需要实时展示的场景。

```json
{
  "action": "translate",
  "text": "Hello world",
  "targetLang": "zh"
}
```

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `action` | string | 否 | `translate`、`summarize`、`chat`，默认 `chat`。 |
| `text` | string | 是 | 输入文本。 |
| `targetLang` | string | 否 | 翻译目标语言，例如 `zh`、`en`、`ja`。 |
| `history` | array | 否 | 多轮对话历史，仅对 `chat` 常用，格式为 `[{ "role": "user", "content": "..." }]`。 |
| `systemPrompt` | string | 否 | 仅对 `chat` 常用；需后端允许 `allow-client-system-prompt`。 |
| `model` | string | 否 | 仅在后端配置了 `allowed-models` 且命中白名单时生效。 |

响应示例：

```json
{
  "success": true,
  "result": "你好世界"
}
```

### `POST /ai-assistant/stream`

兼容流式输出端点，参数与 `/chat` 基本一致。响应类型为 `text/event-stream`，每个未命名 SSE `data:` 帧是一段文本增量。官方 Vue 组件和 Java Client 默认使用此端点。

### `POST /ai-assistant/sse`

标准化 SSE 端点，参数与 `/stream` 一致，但返回带事件类型的 SSE：

```text
event: message
data: delta

event: done
data: [DONE]
```

自定义客户端若需要区分 `message`、`done`、`error` 事件，可使用此端点；普通 SDK 集成优先使用 `/stream`。

### `GET /ai-assistant/models`

返回可供前端选择的模型列表。未配置 `allowed-models` 时，通常只返回当前默认模型；配置白名单后返回白名单列表。

## 文件和链接

### `POST /ai-assistant/file/summarize`

上传文件并生成摘要。

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `file` | multipart | 上传的文件。 |

前端附件选择器与后端摘要、问答、翻译接口统一支持以下 17 种文档扩展名（不区分大小写）：

- 文本：`.txt`、`.md`、`.markdown`、`.csv`、`.tsv`、`.log`、`.json`、`.xml`、`.html`、`.htm`、`.yml`、`.yaml`，按 UTF-8 读取。
- PDF / Word / Excel：`.pdf`、`.docx`、`.doc`、`.xlsx`、`.xls`，由后端解析。

文件上限为 10MB，同时受 Spring multipart 配置限制；`file-max-extracted-chars` 控制提取文本的字符数。支持浏览器未提供 MIME 或提供 `application/octet-stream` 的文件，PDF / Office 仍校验文件签名。图片通过同一附件入口选择，走图片对话流程。

浏览器直连模式可读取上述 12 种文本格式；PDF / Word / Excel 需要在设置中开启「通过 Spring Boot 后端安全转发」。

### `POST /ai-assistant/file/translate`

上传文件并翻译。

| 参数 | 类型 | 说明 |
| --- | --- | --- |
| `file` | multipart | 上传的文件。 |
| `targetLang` | string | 目标语言，默认 `zh`。 |

### `GET /ai-assistant/url-preview?url=...`

从指定 `http(s)` 页面提取标题、短摘要和图片。该接口受 URL 抓取安全策略控制；如果关闭 `url-fetch-enabled`，接口会返回失败。

响应示例：

```json
{
  "success": true,
  "title": "Example",
  "summary": "Lead paragraph ...",
  "imageUrl": "https://example.com/hero.png",
  "imageUrls": ["https://example.com/hero.png"]
}
```

生产环境应保持 `url-fetch-ssrf-protection=true`，并限制抓取大小、超时和注入模型的字符数。

## 健康、统计和运行状态

### `GET /ai-assistant/health`

轻量健康检查，默认不需要鉴权。

### `GET /ai-assistant/stats`

返回调用次数、错误数、按 action 和日期聚合的基础统计。

### `GET /ai-assistant/runtime/config`

返回不含密钥的运行时配置摘要，用于排查上下文路径、功能开关和限制值。生产环境仍建议只在可信网络或鉴权后访问。

聊天接口的错误码说明见 [Chat API](./chat)。
