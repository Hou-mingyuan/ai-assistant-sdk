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

## 私有知识库

可先读取当前身份可见的资料，再对选定的文件版本提问。[指定资料问答](./reference#指定资料问答)包含请求路径、TypeScript 与 Java 示例，以及版本变化、权限失效和引用核对的处理方式。

## 会话

- `GET /ai-assistant/sessions` — 列出当前用户会话。
- `POST /ai-assistant/sessions` — 创建会话。
- `GET /ai-assistant/sessions/{id}` — 读取会话。
- `PUT /ai-assistant/sessions/{id}` — 保存会话。
- `DELETE /ai-assistant/sessions/{id}` — 删除会话。

每个请求先经过宿主认证。单租户系统可使用 Servlet 的 `getUserPrincipal()`，用户名必须稳定、不可由请求参数任意指定。多租户系统可以让认证后的用户对象实现 `KnowledgeIdentityResolver.TenantPrincipal`，或在使用签名租户令牌时同时提供个人身份。普通请求头不能替代登录。仅有共享服务密钥的独立服务可以完成普通问答，但没有个人会话存取权限。

在宿主需要读写同一份服务器记忆时，可以在认证完成后取得与 HTTP 控制器相同的键。

```java
import com.aiassistant.security.ConversationOwner;

// request 是经过宿主认证的 HttpServletRequest
var owner = ConversationOwner.require(request);
var sessions = sessionStore.list(owner.storageKey());
var memory = memoryProvider.getMemory(owner.memoryKey("trip-review"));
```

- `/chat`、`/stream` 和 `/sse` 在请求开始时绑定记忆。无有效身份、未指定 `sessionId` 或由客户端逐次选择上游时，服务不附加或保存个人记忆。请求中显式提供的 `history` 独立处理。启用隐私遮罩时，写入短期记忆前会再次处理用户消息和回复。
- `/sessions` 的响应带有 `Cache-Control: private, no-store`。401 表示需要登录或服务凭据，403 表示身份信息无效或冲突。其他账号的编号与不存在的编号均返回 404。请在切换用户时丢弃旧列表、草稿和等待中的操作。
- 删除已保存会话时，服务会先核对归属，通知 `ConversationMemoryProvider.removeForSessionDeletion` 清除同一编号的记忆。自定义持久化提供者应实现删除并传播失败，按需失效其他副本的本地缓存。内置提供者无法替宿主清除独立缓存、备份或日志。
- 503 表示存储暂时不可用。请保留原视图和草稿，提示用户稍后再试。写入失败后应先核对当前状态，不自动重复创建。旧键没有可确认的归属时不得按新登录人读取。

## 运行状态

- `GET /ai-assistant/health` — 轻量健康检查。
- `GET /ai-assistant/runtime/config` — 不含密钥的运行时摘要。
- `GET /ai-assistant/stats` — 调用和错误统计。

请求参数、认证与示例见 [REST API 参考](./reference)；聊天响应与错误说明见 [Chat API](./chat)。
