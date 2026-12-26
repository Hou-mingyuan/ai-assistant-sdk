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

### 性能与资源限制

| 配置项 | 默认值 | 说明 | 调整建议 |
| --- | --- | --- | --- |
| `timeout-seconds` | `60` | 调用 LLM 的超时时间。 | 长文摘要或慢模型可调大，但不要无限增大。 |
| `max-tokens` | `2048` | 模型最大输出 Token。 | 按成本和结果长度调整。 |
| `temperature` | `0.7` | 模型随机性。 | 客服、知识问答等稳定场景可降低。 |
| `llm-max-retries` | `2` | 非流式请求的瞬时错误重试次数。 | 网络不稳定时保留默认；高并发场景注意重试放大流量。 |
| `rate-limit` | `0`（Starter）/ `60`（独立服务） | 每客户端每分钟限流。 | 单实例可用内置限流，多实例建议在网关或 Redis 层统一。 |
| `rate-limit-distributed` | `true` | Redis 可用时是否优先注册 `RedisRateLimitFilter`。 | 多副本场景保持默认；未接入 Redis 的独立服务请把限流前移到网关。 |
| `rate-limit-per-action` | 空 | 按 `chat`、`stream`、`file` 等动作覆盖限流。 | 对上传等重操作单独设置更低配额。 |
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
| `allowed-models` | 空 | 允许前端选择的模型白名单。 | 需要模型下拉切换时配置。 |
| `system-prompt` | 空 | 服务端默认系统提示词。 | 需要统一助手角色、语气或边界时配置。 |
| `allow-client-system-prompt` | `true` | 是否允许请求体覆盖系统提示词。 | 生产环境如需统一角色，可关闭。 |
| `client-system-prompt-max-chars` | `4000` | 客户端自定义系统提示词最大字符数。 | 前端开放个性化输入时保留上限。 |

### 文件处理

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
| `theme` | `light` | 主题，可选 `light`、`dark`、`auto`。 | 跟随宿主系统时使用 `auto`。 |
| `locale` | `en` | UI 语言。 | 中文项目通常设为 `zh`。 |
| `persistHistory` | `false` | 是否在浏览器保存对话历史。 | 涉及敏感信息时谨慎开启。 |
| `autoMountToBody` | `false` | 是否自动挂载到 `document.body`。 | 已在模板中写 `<AiAssistant />` 时不要开启。 |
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
```

后台统一模型才需要另外填写可选的 `provider`、`api-key`、`base-url` 和 `model`。界面模型连接保存在当前浏览器。

多副本部署时，`rate-limit-distributed=true` 只有在运行时存在 Redis 客户端并配置了 Redis 连接后才会真正接管限流；否则请在 API 网关或平台层统一限流。

上线前建议再按 [生产上线清单](./production-checklist) 逐项检查。

## PostgreSQL 只读查库

在聊天框发送 `查库` 可查看授权的数据表、字段类型和外键。发送 `查库：你的问题` 或 `/db 你的问题` 可按自然语言查询。使用浏览器中配置的模型时，请开启后端转发，并在后端列出允许接收表结构的模型服务地址。

Vue 小助手的显式查库问答只在当前聊天界面显示，不进入自动上下文、提示词回忆或浏览器会话存储，也不会在重新生成普通回答时附带。切换或刷新会话后如需再次查看，请重新查库。已有历史中能识别为查库的成对消息会在恢复时过滤。该保护针对小助手自动生成的历史，不替代宿主对自行传入的历史、导出或服务端数据库访问的授权控制。

```yaml
ai-assistant:
  database:
    enabled: true
    url: jdbc:postgresql://127.0.0.1:5432/assistant_lab
    username: assistant_reader
    password: ${ASSISTANT_READER_PASSWORD}
    schema: tenant_shop
    tenant: default
    access:
      mode: scoped
      tables:
        orders:
          columns: [id, status, amount]
          tenant-column: tenant_id
          user-column: owner_id
    trusted-model-urls:
      - https://api.openai.com/v1
```

独立服务已包含 PostgreSQL JDBC 驱动。自行集成 Spring Boot Starter 时，在宿主应用增加运行时依赖 `org.postgresql:postgresql`。数据库账号只需目标 schema 的 USAGE 和获批业务表或字段的 SELECT 权限。数据库账号的读取权限只是上限，不能替代应用层授权。

**升级迁移：默认 `scoped`。** 仅配置连接不会再隐式共享数据库账号的读取范围。没有可用的授权映射或策略时，系统在连接数据库、请求规划模型之前拒绝查库，错误码为 `DATABASE_PERMISSION_ERROR`。同步 HTTP 请求返回 403；已经打开的流以错误帧结束，不把拒绝内容当成回答。普通聊天仍可继续。

- 上面的例子是假设业务表已有 `tenant_id` 和 `owner_id`，它不是十表演示库的配置。把每张可用表及可见列都写入 `access.tables`，并将作用域列对应到真实租户和用户字段。作用域列仅用于过滤，不必列为可见字段；多租户映射必须有租户列。配置用户列时需要宿主提供已认证的用户主体，客户端提交的租户或用户头不能自行授予权限。 `database.tenant` 仍是此实例查库所允许的租户；宿主用户主体的租户须与经过验证的租户匹配。共享 token 不是用户身份。
- 动态范围可改为提供一个 `DatabaseAccessPolicy` Bean，返回带修订号的表、列和行范围授权。动态策略不能与静态表映射或共享模式同时启用。后端会在关键阶段复查授权，复查时发现撤权或范围变化就拒绝旧结果。
- 只有部署方已确认数据库只读账号的完整可见范围可供经过授权的使用者共享，才显式选 `ai-assistant.database.access.mode: shared-reader`，并移除 `access.tables`。没有归属列的十表合成演示库可在隔离环境中明确使用这种模式；它不是多租户隔离方案，也不是缺少身份或映射时的默认退路。

### 先筛记录还是先求合计

假设当前账号可以查看订单号和收退款记录。某笔订单有三条收款变动，分别是 80.02 元、30.05 元和 −10.00 元，合计为 100.07 元。

- “查库：先按订单算净收款，只列出净收款超过 100.06 元的订单号，按合计从高到低排序。”这笔订单会保留，结果只显示订单号。
- 把门槛改为“超过 100.08 元”，这笔订单就不符合了。
- “只统计单笔超过 100.06 元的记录”会先筛掉三条记录。需要合计时请说清楚“按订单合计后再筛选”。

以下为规划模型返回给只读编译器的结构示例。聊天调用方仍然传自然语言。示例假设当前授权目录里的 `fk2` 连接收款记录与订单，退款记录用负数表示。其他项目要以各自的字段、关联编号和业务口径为准。

```json
{
  "from": "payments",
  "joins": ["fk2"],
  "select": [
    { "column": "orders.id", "as": "订单号" },
    { "column": "payments.amount", "aggregate": "SUM", "as": "合计", "hidden": true }
  ],
  "having": [{ "as": "合计", "op": ">", "value": "100.06" }],
  "order": [{ "as": "合计", "direction": "DESC" }]
}
```

- `filters` 约束原始记录，`having` 在汇总后比较数值统计列。可以同时使用。后者最多 8 条，按“并且”组合，比较符支持 `=`、`<>`、`<`、`<=`、`>`、`>=`。金额建议按十进制字符串传入，避免中途经过浮点数丢失精度。
- `hidden: true` 只用于已授权、实际参与筛选或排序的辅助列。至少显示一列。分组时不允许用隐藏的明细列暗中改变分组。即使不显示金额，排序和门槛也可能透露其范围，未获授权的字段须从授权清单中排除。
- 单表且没有预聚合时允许使用完整、精确匹配的普通列名。联表仍应写明表名与完整字段。辅助列同样检查可见范围、关联条件和是否会重复累计。
- 重新规划不应丢失原筛选、排序或门槛。条件无法原样保留时，助手会提示用户确认。模型如果一开始误解了问题，仅靠格式检查无法判断业务口径是否正确。

用[临时数据库示例](#在隔离环境核对升级)验证时，分别检查普通问答、流式回答和另一个账号被拒绝的情况。该用例给定查询步骤，不代表任意模型都能从原话生成正确步骤。

### 在隔离环境核对升级

1. 先保留旧的仅连接配置：用已认证的测试身份发送 `查库：列出我的订单金额`，预期同步返回 403（`DATABASE_PERMISSION_ERROR`），普通聊天仍能回答。
2. 启用上面的表映射或宿主授权策略后，用同一身份发同一问题。核对只返回自己有权看的合成订单；同租户其他人和另一租户的测试记录均不得出现。目录只识别 PostgreSQL 普通表和分区表，不把 SQL `VIEW` 作为查询目录项。
3. 更换为未授权的测试身份，或在宿主撤销当前授权：同步查库应返回 403，已建立的流应以错误事件结束；回到原来的普通会话继续提问，确认普通模型请求未携带查库问题或结果。浏览器历史的验证另按本节开头的规则检查。

仓库的本地探针可重做这组检查。需要可信的本地 Service JAR、其 SHA-256、本机 PostgreSQL 的 `bin` 目录（按非管理员/非 root 方式运行 `initdb`）、JDK 21+ 和 Python 3.11+。探针自建临时合成库与宿主，监听回环随机端口，使用固定的本地规划器替身，不读取用户密钥或连接外部模型、数据库。

```bash
python e2e/scoped-db-migration/verify.py --service-jar "<本地 Service JAR>" --sha256 "<64 位十六进制 SHA-256>" --postgres-bin "<本机 PostgreSQL bin>"
```

后端每次读取当前 PostgreSQL 目录，把表结构、外键和问题交给模型规划。它按目录校验字段和关联，在只读事务中执行参数化 SELECT，并以中文表头展示查询结果。聊天响应不显示执行的 SQL 或绑定参数；应用正常日志只记录查库成功/失败状态，不记录查询语句、绑定参数或结果。数据库或驱动自身的日志仍由部署方管理。支持按外键内连接、筛选、分组聚合、乘积和排序，单次最多返回 100 行，SQL 执行上限为 5 秒。测试库的十表脚本位于仓库的 `ai-assistant-demo/examples/postgres/shop.sql`。
