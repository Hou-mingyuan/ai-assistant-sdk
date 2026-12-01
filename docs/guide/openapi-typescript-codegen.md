# OpenAPI → TypeScript 类型生成

后端静态契约位于 `docs/api/openapi.json`，前端生成类型位于 `ai-assistant-ui/src/types/api-generated.d.ts`。当前快照覆盖对话、模型发现、文件、链接、会话、统计与运行时摘要。

## 启用服务端 OpenAPI

Starter 宿主引入 `ai-assistant-observability-support`，再设置：

```properties
ai-assistant.openapi.enabled=true
```

独立服务已依赖支持包。Springdoc 默认地址为 `/v3/api-docs`，宿主可修改路径；访问前应核对实际应用与反向代理配置。暴露范围由宿主认证或网关控制，接入示例见 [支持包快速开始](./observability-support-quick-start)。

## 从静态快照生成

在仓库根目录执行：

```bash
node scripts/generate-frontend-types.mjs --spec-file docs/api/openapi.json
```

只检查差异，不修改已提交类型：

```bash
node scripts/generate-frontend-types.mjs --spec-file docs/api/openapi.json --check
```

脚本通过 `npx` 调用 `openapi-typescript@7`，临时文件位于 `.openapi-tmp/`。使用已有快照无需启动后端，首次调用工具需要网络。

## 从运行服务刷新

先确认真实 OpenAPI URL，然后显式传入，避免脚本默认路径与宿主不同：

```bash
node scripts/refresh-openapi-snapshot.mjs --url http://localhost:8080/v3/api-docs
```

也可读取已导出的文件：

```bash
node scripts/refresh-openapi-snapshot.mjs --spec-file path/to/openapi.json
```

刷新会更新快照和前端类型，提交前应一并审查。

## 前端引用

```ts
import type { components } from '@/types/api-generated';

type ChatRequest = components['schemas']['ChatRequest'];
type ChatResponse = components['schemas']['ChatResponse'];
```

当前 API helper 复用聊天、模型列表、文件响应、URL 预览等生成类型。Controller、请求或响应 DTO 改动时，应核对快照与生成类型是否同步：

```bash
node scripts/openapi-type-sync-guard.mjs --base origin/main --head HEAD
```

## 边界

OpenAPI 描述 HTTP 请求和响应结构；SSE 帧格式仍以 [流式对话指南](./chat) 和 [Chat API](../api/chat) 为准。自由结构的 Map 可能生成 `Record<string, unknown>`，需要更精确类型时应先收紧服务端 DTO。
