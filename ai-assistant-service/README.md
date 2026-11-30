# AI Assistant Service

`ai-assistant-service` 是独立部署启动器，复用 `ai-assistant-spring-boot-starter`，用于把小助手能力作为单独 HTTP 服务运行。

Docker 镜像会使用 Spring Boot layered jar，把依赖、Spring Boot loader、快照依赖和应用代码拆成独立层，减少代码变更后的镜像重传和重建成本。

仓库根目录的 `.dockerignore` 使用白名单模式，只把 `ai-assistant-server` 和 `ai-assistant-service` 的构建必需文件传入 Docker 上下文；如果后续服务模块依赖新的本地目录，需要同步更新 `.dockerignore`。

适用场景：

- 不想改已有业务后端，只想部署一个统一 AI 助手服务。
- 多个前端或业务系统共用同一套模型配置、鉴权和限流。
- 需要 Docker / docker compose 方式私有化部署。

## 本地打包

先安装 starter 到本地 Maven 仓库，再打包服务模块：

```bash
mvn -q -f ../ai-assistant-server/pom.xml \
  -DskipTests \
  -Dspotless.check.skip=true \
  -Dcheckstyle.skip=true \
  -Djacoco.skip=true \
  install

mvn -q -f pom.xml -DskipTests package
```

生成的可执行 jar：

```text
target/ai-assistant-service-1.0.1.jar
```

## Docker 运行

在仓库根目录执行：

```bash
copy .env.example .env
# 对外部署时设置访问令牌和 CORS；模型在助手界面配置，后台模型参数可留空。
docker compose up -d --build
```

模型在助手界面设置中填写供应商、Base URL、API Key 和模型，点击「保存并应用」即可使用。有助手后端地址时默认经后端转发，无需额外开关。后台 `AI_ASSISTANT_PROVIDER`、`AI_ASSISTANT_API_KEY`、`AI_ASSISTANT_BASE_URL` 和 `AI_ASSISTANT_MODEL` 只在后端提供统一模型时填写。界面连接保存在当前浏览器，更换浏览器或清除本地存储后需要重新配置。

启动后可以执行轻量烟测，确认健康检查、Actuator 存活/就绪探针、鉴权行为和运行时配置摘要正常：

```bash
node scripts/smoke-standalone-service.mjs http://localhost:8080/ai-assistant change-me
```

发布 GitHub Release 后，工作流会构建并推送独立服务镜像到 GHCR：

```text
ghcr.io/hou-mingyuan/ai-assistant-service
```

发布流程会再拉取刚发布的 GHCR 镜像并执行烟测，确认远程镜像可运行。
如果仓库配置了 `DOCKERHUB_USERNAME`、`DOCKERHUB_TOKEN` 和可选的 `DOCKERHUB_REPOSITORY`，Release 会在 GHCR 镜像烟测通过后继续推送 Docker Hub 镜像。

Helm chart 默认也使用这个镜像仓库；如果你使用私有镜像仓库，可以覆盖 `image.repository` 和 `image.tag`。

如果只想拉取已发布镜像运行，不做本地构建，可以使用：

```bash
docker compose -f docker-compose.ghcr.yml up -d
```

生产环境推荐使用带必填项校验的模板：

```bash
docker compose -f docker-compose.prod.yml up -d
```

反向代理示例见仓库根目录：

```text
deploy/nginx/ai-assistant.conf
deploy/caddy/Caddyfile
```

Kubernetes 部署可以使用仓库内 Helm chart：

```bash
helm upgrade --install ai-assistant ./helm/ai-assistant \
  --set secrets.accessToken=your-client-token \
  --set env.AI_ASSISTANT_ALLOWED_ORIGINS=https://your-frontend.example.com
```

`secrets.apiKey` 保持空值即可使用界面模型；仅后台统一模型需要额外设置它及对应的 provider、Base URL 和 model。

Chart 已包含 Deployment、Service、可选 Ingress 和可选 HPA，探针默认使用 `/ai-assistant/health`，并会跟随 `env.AI_ASSISTANT_CONTEXT_PATH`。未配置后台凭据且未使用 Demo 时，当前聚合 `/actuator/health` 会受模型健康指标影响返回 `DOWN` / HTTP 503，不将它作为界面模型模式的唯一探针。详见 [部署排障](../docs/guide/troubleshooting.md)。

可以通过 `.env` 调整宿主机端口、模型请求参数、功能开关和资源限制。例如：

```env
AI_ASSISTANT_PORT=8080
SERVER_PORT=8080
AI_ASSISTANT_CONTEXT_PATH=/ai-assistant
AI_ASSISTANT_TIMEOUT_SECONDS=60
AI_ASSISTANT_MAX_TOKENS=2048
AI_ASSISTANT_LLM_MAX_RETRIES=2
AI_ASSISTANT_WEBSOCKET_ENABLED=false
AI_ASSISTANT_URL_FETCH_SSRF_PROTECTION=true
AI_ASSISTANT_EXPORT_MAX_MESSAGES=2000
AI_ASSISTANT_CHAT_HISTORY_MAX_CHARS=48000
```

如果构建卡在 `docker.io/library/maven` 或 `docker.io/library/eclipse-temurin` 的 metadata/token 拉取阶段，说明当前网络访问 Docker Hub 不稳定。可以先配置 Docker 镜像加速器，或提前拉取基础镜像：

```bash
docker pull maven:3.9.11-eclipse-temurin-21
docker pull eclipse-temurin:17-jre-alpine
```

如果基础镜像能拉取，但 Maven 依赖下载中断，可以把宿主机代理显式传入 Docker 构建。Docker Desktop 中容器访问宿主机代理时通常使用 `host.docker.internal`：

```bash
docker build ^
  --build-arg HTTP_PROXY=http://host.docker.internal:7897 ^
  --build-arg HTTPS_PROXY=http://host.docker.internal:7897 ^
  --build-arg http_proxy=http://host.docker.internal:7897 ^
  --build-arg https_proxy=http://host.docker.internal:7897 ^
  --build-arg MAVEN_OPTS="-Dhttp.proxyHost=host.docker.internal -Dhttp.proxyPort=7897 -Dhttps.proxyHost=host.docker.internal -Dhttps.proxyPort=7897" ^
  -t ai-assistant-service:local .
```

使用 docker compose 时，也可以直接在 `.env` 中加入：

```env
DOCKER_BUILD_HTTP_PROXY=http://host.docker.internal:7897
DOCKER_BUILD_HTTPS_PROXY=http://host.docker.internal:7897
DOCKER_BUILD_MAVEN_OPTS=-Dhttp.proxyHost=host.docker.internal -Dhttp.proxyPort=7897 -Dhttps.proxyHost=host.docker.internal -Dhttps.proxyPort=7897
```

默认接口：

```text
GET  http://localhost:8080/actuator/health
GET  http://localhost:8080/ai-assistant/health
POST http://localhost:8080/ai-assistant/chat
POST http://localhost:8080/ai-assistant/stream
POST http://localhost:8080/ai-assistant/sse
POST http://localhost:8080/ai-assistant/export
```

如果修改了 `AI_ASSISTANT_CONTEXT_PATH`，业务接口和容器健康检查会一起切换到新的路径。

默认 compose 配置会以只读容器文件系统运行，并给 `/tmp` 挂载临时内存目录。服务日志输出到标准输出，不需要写入镜像内的应用目录。

容器默认启用 Spring Boot 优雅停机，并给 Docker 停止流程预留 30 秒窗口，适合滚动更新或手动重启：

```env
SERVER_SHUTDOWN=graceful
SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=20s
AI_ASSISTANT_STOP_GRACE_PERIOD=30s
```

compose 默认也提供资源和日志保护，避免异常请求或日志量过大拖垮宿主机：

```env
AI_ASSISTANT_MEMORY_LIMIT=768m
AI_ASSISTANT_CPUS=1.0
AI_ASSISTANT_LOG_MAX_SIZE=10m
AI_ASSISTANT_LOG_MAX_FILE=3
SPRING_PROFILES_ACTIVE=prod
```

Actuator 默认只暴露 `health,info`。如果需要暴露 `metrics`，建议先通过网关或内网策略保护，再设置：

```env
MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics
```

`/actuator/info` 会包含 Maven 构建信息和应用镜像名，便于确认当前容器版本。镜像也会写入 OCI 标签，可通过以下命令查看：

```bash
docker image inspect ai-assistant-service:local
```

生产环境建议至少设置：

```env
AI_ASSISTANT_ACCESS_TOKEN=change-me
AI_ASSISTANT_ALLOWED_ORIGINS=https://your-frontend.example.com
AI_ASSISTANT_RATE_LIMIT=60
AI_ASSISTANT_ALLOW_CLIENT_SYSTEM_PROMPT=false
AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH=false
```

如果部署成多副本，不要只依赖默认进程内状态。限流应前移到 API 网关，或在宿主 Spring Boot 应用中提供 `StringRedisTemplate` 让 `RedisRateLimitFilter` 自动接管；会话、RAG 向量库、对话记忆和 Token 配额也需要 Redis、数据库或外部向量库等共享存储。发布前建议运行：

```bash
node scripts/multi-replica-config-lint.mjs --replicas 2 --strict
```
