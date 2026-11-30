# 生产上线检查清单

上线前建议逐项确认。这个清单适用于独立服务 Docker / Compose 部署，也可作为 Kubernetes 部署前的基础检查。

## 镜像和版本

- [ ] 使用固定镜像标签，不要在生产发布脚本里依赖浮动的 `latest`。
- [ ] 记录镜像 digest，部署单或变更单里能追溯到具体不可变镜像。
- [ ] Release 后确认 GHCR 镜像烟测通过。
- [ ] Release 工作流里的 Trivy 扫描通过，或者已记录可接受的例外风险。
- [ ] 如需合规留痕，已保存或能重新查询镜像 SBOM 和 provenance。
- [ ] 如果同步 Docker Hub，确认已配置 `DOCKERHUB_USERNAME`、`DOCKERHUB_TOKEN` 和可选的 `DOCKERHUB_REPOSITORY`。
- [ ] 记录当前部署的镜像名、标签和 Git commit。

## 接口与模型配置

- [ ] `AI_ASSISTANT_CONTEXT_PATH` 和前端 `baseUrl` 一致。
- [ ] 在助手设置中配置供应商、Base URL、API Key 和模型，并点击「保存并应用」。有后端地址时默认经后端转发，无需在后台重复填写模型或启用转发开关。
- [ ] 已确认界面模型连接保存在当前浏览器，更换浏览器或清除本地存储后需要重新配置。
- [ ] 仅在后端提供统一模型时，配置 `AI_ASSISTANT_PROVIDER`、`AI_ASSISTANT_API_KEY`、必要的 `AI_ASSISTANT_BASE_URL` 和 `AI_ASSISTANT_MODEL`；这些参数不是界面模型模式的部署必填项。

## 鉴权和跨域

- [ ] `AI_ASSISTANT_ACCESS_TOKEN` 已配置，且不是示例值。
- [ ] 前端通过 `X-AI-Token` 传递访问 Token。
- [ ] `AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH=false`。
- [ ] `AI_ASSISTANT_ALLOWED_ORIGINS` 使用明确域名，不使用 `*`。
- [ ] Kubernetes / Helm 部署时，访问 Token 通过 Secret 注入；只有配置后台统一模型、管理令牌或后台运行时密钥持久化时，才另外注入对应的 `AI_ASSISTANT_API_KEY`、`AI_ASSISTANT_ADMIN_TOKEN` 或 `AI_ASSISTANT_RUNTIME_CONFIG_SECRET_KEY`，不写入普通 ConfigMap 或镜像。
- [ ] 如果生产环境需要统一助手角色，`AI_ASSISTANT_ALLOW_CLIENT_SYSTEM_PROMPT=false`，前端同步关闭 `showSystemPromptEditor`。
- [ ] 只有通过管理接口修改后台统一模型时，才设置独立 `AI_ASSISTANT_ADMIN_TOKEN`，并只在可信管理入口传入前端 `adminToken`；普通助手设置中保存当前浏览器的模型连接不需要管理令牌。
- [ ] 只有后台运行时模型 API key 需要重启后保留时，才设置高强度 `AI_ASSISTANT_RUNTIME_CONFIG_SECRET_KEY`；此配置不用于保存浏览器中的模型连接。
- [ ] 管理端、连接器管理和 MCP Server 未暴露，除非已有额外鉴权保护。
- [ ] 代理、网关和应用日志都不会记录 `X-AI-Token`、模型 API Key 或上游 Authorization 头。
- [ ] 公开前端包里没有写死长期高权限 Token；如需前端直接传 Token，优先使用短期令牌。
- [ ] 如果前端和助手服务跨域部署，已确认 `allowed-origins` 中的协议、域名和端口与浏览器地址栏完全一致。
- [ ] 如果使用 Cookie、统一登录态或网关鉴权，已确认它不会绕过 `X-AI-Token` 或让未授权页面调用助手接口。

## 高风险功能开关

- [ ] `AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION=true`，且没有为了调试内网链接而在生产关闭。
- [ ] 如果不需要链接正文抓取，已设置 `AI_ASSISTANT_URL_FETCH_ENABLED=false`。
- [ ] 如果启用链接抓取，已确认 `AI_ASSISTANT_URL_FETCH_MAX_BYTES`、`AI_ASSISTANT_URL_FETCH_TIMEOUT_SECONDS` 和 `AI_ASSISTANT_URL_FETCH_MAX_CHARS_INJECTED` 有明确上限。
- [ ] `AI_ASSISTANT_HEADLESS_FETCH_ENABLED=false`，除非确实需要抓取 JS 渲染页面，并且运行环境已隔离。
- [ ] `AI_ASSISTANT_ADMIN_ENABLED=false`，除非管理接口只在受保护网络或网关后开放。
- [ ] `AI_ASSISTANT_CONNECTOR_MANAGEMENT_ENABLED=false`，除非只有可信管理端可以动态注册或卸载连接器。
- [ ] `AI_ASSISTANT_MCP_SERVER_ENABLED=false`，除非 MCP 调用方身份、权限和网络边界都已确认。
- [ ] 如果启用 RAG，已确认知识库录入接口、命名空间、租户隔离和向量存储访问权限。

## 限流和资源

- [ ] `AI_ASSISTANT_RATE_LIMIT` 已按业务流量设置。
- [ ] 多副本部署时，已确认 `AI_ASSISTANT_RATE_LIMIT_DISTRIBUTED=true` 仅在 Redis 客户端和 Redis 连接都存在时生效；否则限流已前移到 API 网关或平台层。
- [ ] 如果配置了分 action 限流，`chat`、`stream`、`export`、`file` 等重操作都有合理配额。
- [ ] 多副本部署时，不只依赖进程内限流；已在网关、Redis 或平台层做统一限流。
- [ ] `AI_ASSISTANT_TIMEOUT_SECONDS` 能覆盖模型响应时间，但不会无限等待。
- [ ] `AI_ASSISTANT_CHAT_MAX_TOTAL_CHARS` 和 `AI_ASSISTANT_CHAT_HISTORY_MAX_CHARS` 保持默认或有明确上限。
- [ ] `AI_ASSISTANT_MULTIPART_MAX_FILE_SIZE` 和 `AI_ASSISTANT_MULTIPART_MAX_REQUEST_SIZE` 已按上传场景设置。
- [ ] `AI_ASSISTANT_FILE_MAX_EXTRACTED_CHARS`、`AI_ASSISTANT_EXPORT_MAX_MESSAGES` 和 `AI_ASSISTANT_EXPORT_MAX_TOTAL_CHARS` 已按业务场景设置。
- [ ] 如果允许导出图片，`AI_ASSISTANT_EXPORT_MAX_IMAGE_BYTES` 和 `AI_ASSISTANT_EXPORT_MAX_IMAGE_URLS` 有明确上限。
- [ ] Compose 或平台层已设置内存、CPU 和日志滚动限制。

## 多副本部署的 In-Memory 状态

启动时启动器会判断当前 JVM 是否像多副本部署（命中 `KUBERNETES_SERVICE_HOST` 或 HOSTNAME 形如 `<name>-<hash>-<suffix>` / `<name>-N`），如果是且关键状态组件还在使用默认的 in-memory 实现，会按组件分别打 `WARN`：

- [ ] 如果启用多副本 RAG，宿主已实现并注入经过持久化、租户、维度和故障契约测试的共享 `VectorStore`，替换默认 `InMemoryVectorStore`；仓库本身不交付外部数据库适配器。
- [ ] 已配置 `spring-data-redis` 让自动装配的 `RedisSessionStore` 接管，或自行注册 `SessionStore` Bean，避免会话只在写入它的副本可见。
- [ ] 已确认 `TokenUsageTracker` 在多副本下的有效配额是 `quota * replicas`；对硬性配额场景，把额度统计放到上游网关或共享后端。
- [ ] 已注册 `RedisConversationMemoryProvider` 或自定义 `ConversationMemoryProvider`，让长期事实和滚动历史能跨副本共享。
- [ ] 如果上面任何一项没替换，已在变更单中明确标注「该能力暂不支持多副本一致性」，并和业务方对齐。

## 网络和反向代理

- [ ] 反向代理公开路径和 `AI_ASSISTANT_CONTEXT_PATH` 一致。
- [ ] SSE 流式接口关闭了代理缓冲。
- [ ] 前端生产环境优先使用同源 `/ai-assistant` 路径；如果跨域访问，CORS
      白名单只包含真实前端域名。
- [ ] 只公开 `/actuator/health` 和 `/actuator/info`，不要开放全部 Actuator 端点。
- [ ] TLS、域名和前端 `baseUrl` 使用最终用户可访问地址。
- [ ] 如果模型 API 需要代理，已确认容器内网络能访问代理或模型网关。

## 日志和可观测性

- [ ] 生产环境设置 `SPRING_PROFILES_ACTIVE=prod` 或 `json`，启用结构化日志。
- [ ] 日志采集平台能按 `requestId`、`traceId`、`tenantId` 检索。
- [ ] `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info`，除非 metrics 已由内网或网关保护。
- [ ] 如果开放 `metrics`，确认它只在内网、网关鉴权或监控系统网络内可访问。
- [ ] `/ai-assistant/runtime/config` 只输出不含密钥的摘要，但仍建议只在可信网络或鉴权后访问。
- [ ] 告警系统覆盖容器重启、健康检查失败、上游模型错误率和 429。
- [ ] 日志脱敏规则覆盖 `X-AI-Token`、模型 API Key、用户上传文件名和上游请求头。
- [ ] 已确认模型调用失败时日志只输出响应摘要，不输出完整 Prompt、上传文件正文或密钥。

## Actuator 和健康检查

- [ ] 对外只暴露必要健康检查路径，例如 `/actuator/health`、`/actuator/info` 和 `/ai-assistant/health`。
- [ ] Kubernetes 或容器平台使用轻量 `${AI_ASSISTANT_CONTEXT_PATH}/health` 或已启用的 `/actuator/health/liveness`、`/actuator/health/readiness` 作为探针，接口路径与实际部署一致。
- [ ] 已知当前限制：未配置后台模型凭据且未使用 Demo 时，模型健康指标会使聚合 `/actuator/health` 返回 `DOWN` / HTTP 503；界面模型请求不会回写这些后台凭据。此时不将聚合端点作为唯一探针，也不通过重复配置后台 Key 来掩盖该问题。模型可用性通过界面真实对话单独验证。
- [ ] `/actuator/info` 中的镜像名、版本、修订号和构建时间可用于定位当前运行版本。
- [ ] 不把 `/actuator/env`、`/actuator/configprops`、`/actuator/heapdump` 等敏感端点暴露到公网。
- [ ] 如果平台统一接管健康检查，仍保留一个轻量业务健康接口用于排查助手上下文路径是否正确。

## 上线前验证

- [ ] `docker compose -f docker-compose.prod.yml config` 通过。
- [ ] 按本清单核对模型配置方式、访问令牌、CORS 和资源限制。使用后台统一模型时，可执行现有生产配置检查：

```bash
node scripts/production-config-lint.mjs --strict --file .env
```

- [ ] 如需将后台统一模型配置检查串入项目检查，可执行：

```bash
node scripts/project-health-check.mjs --prod-config --strict
```

当前这两个检查命令仍要求后台 API Key：界面模型模式会因 `missing-api-key` 失败，不能将该结果视为服务无法启动或要求重复配置后台模型。此模式按本清单逐项核对，并单独处理脚本输出的其他问题；不要填入虚假 Key，也不要把该脚本作为界面模型模式的唯一发布门禁。

- [ ] 容器启动后执行烟测：

```bash
node scripts/smoke-standalone-service.mjs https://assistant.example.com/ai-assistant your-token
```

- [ ] 前端页面能完成一次普通对话或摘要请求。
- [ ] 反向代理下 SSE 流式输出是实时的。
- [ ] 401、429、CORS 错误路径都有明确排查办法。

## 回滚准备

- [ ] 上一个可用镜像标签仍可拉取。
- [ ] `.env` 或平台 Secret 有备份。
- [ ] 反向代理配置有回滚版本。
- [ ] 发布后观察窗口内有人值守日志和健康检查。
