# 快速开始

本页用于跑通最小可用链路。开始前请先确认你选择的是哪种接入方式：

- **Starter 集成**：已有 Spring Boot 后端，想让业务系统自己暴露 `/ai-assistant/*` 接口。
- **独立服务部署**：不改业务后端，直接运行 `ai-assistant-service`，前端或其他系统通过 HTTP 调用它。

下面的步骤默认使用 Starter 集成。如果你还没决定部署形态，请先看 [部署路径检查清单](./deployment-checklists)。如果你选择独立服务，请直接阅读 [独立服务部署](./standalone-service) 和 [前端连接独立服务](./frontend-standalone)。

## 1. 添加依赖

```xml
<dependency>
    <groupId>com.aiassistant</groupId>
    <artifactId>ai-assistant-spring-boot-starter</artifactId>
    <version>1.0.1</version>
</dependency>
```

## 2. 配置

模型在助手界面配置时，后端无需填写模型连接参数。若先体验确定性本地输出，可以选择零密钥 Demo，跑通 REST/SSE 链路：

```yaml
ai-assistant:
  provider: demo
```

Demo 响应会明确标识为确定性本地输出。使用真实模型时，完成第 4 步的前端接入，在助手设置中填写供应商、Base URL、API Key 和模型，点击「保存并应用」即可使用。有后端地址时默认经后端转发，无需后台配置模型或启用转发开关。

模型连接保存在当前浏览器；更换浏览器或清除本地存储后需要重新配置。生产环境的访问令牌和 CORS 要求见 [生产上线清单](./production-checklist)。

只有需要后端提供统一模型时，才填写下面的可选配置：

```yaml
ai-assistant:
  api-key: ${AI_ASSISTANT_API_KEY}
  provider: openai        # openai / deepseek / qwen / glm / gemini
  model: gpt-4o
```

## 3. 启动

启动 Spring Boot 应用后，以下端点自动可用：

| 端点 | 方法 | 说明 |
|------|------|------|
| `/ai-assistant/chat` | POST | 同步对话 |
| `/ai-assistant/stream` | POST | SSE 流式 |
| `/ai-assistant/sse` | POST | 标准化 SSE（带事件类型） |
| `/ai-assistant/health` | GET | 健康检查 |
| `/ai-assistant/capabilities` | GET | 能力发现 |
| `/ai-assistant/mcp` | POST | 实验性 MCP JSON-RPC 子集；默认关闭，需显式启用 |
| `/ai-assistant/admin/overview` | GET | 实验性管理端点；默认关闭，需管理令牌 |

## 4. 前端集成

```bash
npm install @ai-assistant/vue
```

```ts
import AiAssistant from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'

app.use(AiAssistant, { baseUrl: '/ai-assistant', locale: 'zh' })
```

然后在模板里放置 `<AiAssistant />`；如果不想改根组件模板，也可以配置 `autoMountToBody: true` 自动挂载。

## 下一步

- 需要完整配置项：阅读 [配置说明](./configuration)。
- 需要在 Starter 和独立服务之间做选择：阅读 [部署路径检查清单](./deployment-checklists)。
- 需要对接远程独立服务：阅读 [前端连接独立服务](./frontend-standalone)。
- 需要确认接口契约：阅读 [聊天 API](../api/chat) 和 [能力发现 API](../api/capabilities)。
- 准备生产上线：阅读 [生产上线清单](./production-checklist)。
- 核对稳定与实验能力：[能力矩阵](../CAPABILITY-MATRIX)。
