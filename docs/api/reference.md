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

## 指定资料问答

适合只查一份月报或制度。Starter 和独立服务均需开启 `ai-assistant.knowledge.enabled=true`，配置私有存储，并由宿主提供已验证的用户和租户身份。共享服务令牌无法替代登录。Vue 面板接入见[只问这份资料](../guide/quick-start#只问这份资料)。

1. 用 `GET /ai-assistant/knowledge/documents?collection=travel` 获取当前用户可见的资料。让用户确认文件名和版本，使用同一行的 `id` 和 `version`。同名文件请同时显示编号供区分。
2. 向 `POST /ai-assistant/knowledge/documents/{id}/versions/{version}/answer` 发送 JSON。将两个占位符替换为上一步的值。`version` 是从 1 开始的存储版本。`asOf` 单独指定制度适用日，可省略。`question` 必填，不能为空白，最多 512 个 UTF-16 单元。

```json
{
  "collection": "travel",
  "question": "2 人同行的上海住宿标准是多少？",
  "asOf": "2025-07-01"
}
```

用户明确选择“全部资料”时才改用 `POST /ai-assistant/knowledge/answer` 查询整个授权集合。**不要将文件编号放进普通问答请求体来限定范围**。只有指定版本的路径会限制文件，旧服务也可能不支持该路径。每次追问都要带上用户确认的范围。

### 回答生成中断

两个知识问答接口都按 HTTP 状态和响应中的 `errorCode` 区分失败原因。仅在 HTTP 502 时使用下表。响应不包含答案或证据。

| `errorCode` | 原因 | 建议提示 |
| --- | --- | --- |
| `KNOWLEDGE_OUTPUT_LIMIT` | 生成或引用复核时，模型明确报告已达到输出长度上限。 | 回答太长，生成中断。已保留问题，可以分开提问或重试。 |
| `KNOWLEDGE_CITATION_MISMATCH` | 开启逐条引文复核后，模型生成的来源编号不在本次证据中，或引文无法在对应证据中逐字连续找到。 | 引文和原文对不上，回答未展示。问题已保留，可修改后发送或重试。 |
| 其他或缺失 | 无法确定具体原因。 | 暂时无法查询，请稍后重试。 |

引文不匹配时，服务在调用模型复核前就停止。若接口返回 HTTP 200 且 `groundingStatus` 为 `insufficient_support`，请展示核对提示和返回的证据，不要显示引文不匹配提示。

在当前用户的面板内保留问题、适用日期、集合及所选版本，允许用户缩小提问范围或手动重试。不要自动重发或切换到全部资料。重试会再次校验身份、权限和资料版本。

知识问答和引用复核只读取模型的正式正文。模型单独返回的思考内容不会展示为答案。仅有思考内容、明确拒答或正文片段格式错误时，接口返回通用 HTTP 502，不展示已收到的片段。

自定义模型适配器应在 `ChatCompletionClient.completeRaw` 中保留上游结束状态。若只提供纯文本，服务无法可靠判断上游是否截断，不能根据字数或句末标点判定答案完整。

### 表格金额的单位检查

对于使用竖线或制表符分列的文本，服务端会检查同一证据片段中明确标注的金额单位，例如“单位：万元”和 `(Dollars in thousands)`。模型回答中带货币标记的数值与表内数值相同，但缺少对应倍率或写错倍率时，服务返回 HTTP 200、`groundingStatus: "insufficient_support"`、`modelCalled: true` 和空的 `claims` 数组。请显示 `answer` 中的核对提示和 `evidence` 中的原文，允许用户修改问题后手动发送。不要将该结果当成金额结论。

普通知识回答和逐条引文复核都执行这项检查。服务不会自动换算金额，也不会为此再次调用模型。混合回答中引用数据库结果的主张沿用原有数据库校验。未识别的单位、跨片段表注、同一片段并列多种倍率以及同值异义可能漏检或误判。检查通过不代表年份、币种、正负号或整条结论已经核实。

#### 期末余额与重复列名

对于“期初、增减、期末”的变动表，以及两个日期下重复排列两列指标的表格，服务可以从已选证据中定位一个候选数值。表头与金额行分处不同片段时，需要同一文档和版本，并且片段重叠的原文一致。定位不额外检索资料，不改变原始证据顺序、引文坐标或问题。若上下文空间不足，优先保留原文。

当表头是“项目、日期、调整额、日期”时，可直接问“表中2025年8月31日列和4月30日列的应收款分别是多少？”同一片段须包含完整表头和唯一匹配行。中间的调整额不作为任一日期的金额。可省略同一年中的一个年份。日期范围、政策适用日仍由原有日期规则处理。

双日期定位成功时，普通回复要引用表格所在片段，每个完整日期后跟对应金额，允许反向列出两组。金额按正负号和括号核对。表头下可以有一行 Markdown 对齐符。同一片段中有明确、无冲突的倍率声明时，两笔金额都要保留倍率。对“单位：万元”这类中文声明，还会核对币种。逐条复核要求一条主张同时引用完整表头和金额行。断行、列数不符、同名行、日期不明确或上下文空间不足时不启用双日期定位。表注单独出现在其他片段时，单位提示只能辅助阅读，请对照原表核实。

成功加入定位提示后，普通回复须包含匹配的数值和表头、金额行对应的来源编号。逐条复核还要检查金额行引文里是否有该数值。检出冲突时响应为 HTTP 200、`groundingStatus: "insufficient_support"`、`modelCalled: true` 和空的 `claims`，保留 `evidence`，不自动重试。混合查库不走单元格定位。

多年度、多份报表、无法对应的日期或行名、断开的片段和复杂合并单元格可能无法定位。此时仍按一般证据问答处理。定位成功只说明找到了候选值，不能单独证明问题的口径、币种或业务含义。

### 从宿主发送问题

下面的函数立即发请求，只在用户点击发送时调用。第三个参数里的 `document` 指定版本，第二个参数里的 `collection` 指定集合。宿主可以通过 `AbortController` 停止等待。SDK 会拒绝包含其他文件或版本证据的结果，错误码为 `INVALID_KNOWLEDGE_RESPONSE`。

```ts
import { answerKnowledge, type KnowledgeDocument } from '@ai-assistant/vue/core'

export function sendQuestion(file: KnowledgeDocument, question: string, signal: AbortSignal) {
  return answerKnowledge(
    '/ai-assistant',
    { collection: file.collection, question },
    { document: { id: file.id, version: file.version }, signal },
  )
}
```

Java 宿主可在已认证的请求中调用 Starter。`identities` 和 `answers` 由宿主注入，`request` 是当前请求。示例把集合固定为 `travel`，保留 HTTP 层对问题长度的检查。文件编号和版本只缩小搜索范围，身份始终由服务端解析。

```java
import com.aiassistant.knowledge.*;
import jakarta.servlet.http.HttpServletRequest;

record TravelQuestions(KnowledgeIdentityResolver identities, KnowledgeAnswerService answers) {
    KnowledgeModels.AnswerResult ask(HttpServletRequest request, String id, int version,
                                     String question, String asOf) {
        var scope = KnowledgeIdentityResolver.requireScope(identities, request);
        if (question == null || question.isBlank() || question.length() > 512) {
            throw new IllegalArgumentException("问题不能为空或超过 512 个字符");
        }
        var file = new KnowledgeDocumentRef(id, version);
        return answers.answer(scope, "travel", question, 5, null, request, asOf, file);
    }
}
```

### 怎样处理响应

| 收到的结果 | 宿主应做什么 |
| --- | --- |
| HTTP 401 或 403 | 清空旧列表、选择、草稿和本次问答，重新确认登录与权限。 |
| HTTP 404 | 资料缺失、当前身份或集合不可见，或服务尚不支持该路径。保留问题，请用户重新选择，勿自动改查整个集合。 |
| HTTP 409 | 版本已变化或生成期间制度冲突。保留草稿并暂停发送，刷新列表后由用户重新选定版本并再次发送。 |
| HTTP 200，`date_clarification` 或 `audience_clarification` | 按 `groundingStatus` 提示补充单一日期或适用人群。核对 `refinement.query` 中的人数等条件，再由用户提交。 |
| HTTP 200，`no_evidence`、`policy_conflict` 或 `insufficient_support` | 展示缺少依据、制度冲突或复核未通过的提示。不要将结果当成业务结论。 |
| HTTP 200，`evidence_provided_unverified` | 展开 `evidence` 查看检索片段，核对版本、日期和金额。回答中的文字编号不能作为可跳转的引文。 |
| HTTP 200，`claims_model_checked` | 在结构化 `claims[].citations[]` 与原文位置一致时可高亮对应引文。模型复核仍可能遗漏条件，重要结论需查阅原文。 |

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
