# 依赖足迹

本页描述当前 Starter、独立服务与前端包的主要运行依赖。详细版本以各模块 `pom.xml` 和前端 lockfile 为准。

## 后端 Starter

| 类别 | 依赖 | 用途 |
| --- | --- | --- |
| 基础运行 | Spring Boot、Validation、Jackson、Caffeine、Micrometer | 自动装配、校验、JSON、缓存与指标。 |
| Web 入口 | Spring Web、WebFlux、Actuator | HTTP/SSE、模型 HTTP 客户端及健康检查；宿主需提供实际运行入口所需依赖。 |
| 文档解析 | PDFBox、Apache POI | 上传 PDF、Word、Excel 后提取文本。 |
| 可选共享存储 | Redis、JDBC | 会话、记忆、限流与 Token 用量；需依赖和运行时连接配置同时满足。 |
| 可选稳定性支持 | Resilience4j | 熔断与重试。 |

OpenAPI、Tracing 与 JSON 日志支持位于 `ai-assistant-observability-support`，见 [支持包快速开始](./observability-support-quick-start)。

## 独立服务

`ai-assistant-service` 显式带入 Web、WebFlux、Actuator、Jackson JSR310 和 JSON 日志编码器。Redis 依赖由 Maven `redis` profile 提供；仅设置连接环境变量不会自动补齐依赖。

## 前端

| 依赖 | 用途 |
| --- | --- |
| Vue | 组件渲染。 |
| `@lucide/vue` | 界面图标。 |
| `dompurify` | 清理 Markdown 渲染 HTML。 |
| `marked` / `marked-highlight` / `highlight.js` | Markdown 与代码高亮。 |

Mermaid 是可选 peer dependency，由宿主按需要安装。当前公开入口为主包、`/core`、`/form-fill`、`/plugin` 和 `/wc`；`/plugin` 是 Vite 集成插件，导出列表见 [前端集成配方](./frontend-recipes)。

## 包体检查

发布构建与包导出检查：

```bash
npm --prefix ai-assistant-ui run build:publish
node scripts/bundle-composition-report.mjs
```

PDF/Office 解析使用的 PDFBox/POI 应随依赖安全扫描维护。多副本存储还需完成实际连接与跨副本读写验证。

构建后运行 `node scripts/refresh-release-baselines.mjs --check` 检查包体变化。确认体积增量合理后，运行 `node scripts/refresh-release-baselines.mjs` 更新 `scripts/.bundle-size-baseline.json`，并随改动审查基线差异。
