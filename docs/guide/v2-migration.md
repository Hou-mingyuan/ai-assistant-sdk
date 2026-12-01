# 前端导入路径

当前版本的可用入口由 `ai-assistant-ui/package.json` 的 `exports` 定义。新接入应使用以下路径：

| 用途 | 导入路径 |
| --- | --- |
| Vue 插件、主组件与公共工具 | `@ai-assistant/vue` |
| 核心 Vue 接入 | `@ai-assistant/vue/core` |
| 表单解析、匹配与填入工具 | `@ai-assistant/vue/form-fill` |
| Vite 集成插件 | `@ai-assistant/vue/plugin` |
| Web Component | `@ai-assistant/vue/wc` |
| 样式 | `@ai-assistant/vue/dist/style.css` |

只导入宿主实际使用的工具；组件内部模块不应通过未公开的源码路径接入。

后端 DTO 有变化时，应检查静态 OpenAPI 快照与前端生成类型，步骤见 [OpenAPI 类型生成](./openapi-typescript-codegen)。
