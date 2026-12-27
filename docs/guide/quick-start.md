# 快速开始

先用同一次 Git 提交构建本地 Service JAR 和 Vue 安装包，再在独立 Vue 3 项目发送首问。这个入口不依赖 SDK 已经发布到公共 npm 或 Maven Central，不需要模型密钥，也不需要 Docker。需要嵌入已有 Spring Boot 后端时，见文末的 Starter 路径。

## 1. 构建同一提交的两个包

先准备 JDK 21、Maven 3.9+、curl 和 Node.js 22。在不覆盖现有改动的干净检出中记录 `git rev-parse HEAD` 的输出，并从同一份源码执行：

```bash
java scripts/InstallSpringLts.java
mvn -B -pl ai-assistant-service -am -DskipTests package
npm --prefix ai-assistant-ui ci
npm --prefix ai-assistant-ui run build:publish
cd ai-assistant-ui
npm pack
cd ..
```

`InstallSpringLts.java` 将校验过的 Spring 回移补丁装入本机 Maven 仓库；首次构建需要能下载构建依赖。`build:publish` 和 `npm pack` 仅构建本地文件，不向注册表发布。构建结束后记下 `ai-assistant-service/target/` 中的服务 JAR，以及 `npm pack` 最后一行给出的 `.tgz` 文件名。验证或交付某次修复时，记录两个文件的 SHA-256，对照提交与实际安装文件，不只比较版本数字。 成对交接时可使用[本地成品记录工具](./local-sdk-artifact-pair)。

## 2. 启动只监听本机的 Demo 服务

从仓库根运行下面的命令。示例使用 `1.0.1`，如果构建产物不同，以实际 JAR 文件名为准。

```bash
java -jar "ai-assistant-service/target/ai-assistant-service-1.0.1.jar" --server.address=127.0.0.1 --server.port=8090 --ai-assistant.provider=demo --ai-assistant.api-key=
```

可在本机打开 `http://127.0.0.1:8090/ai-assistant/health` 确认已启动。Demo 是确定性本地输出，不调用真实模型。这是开发演示，不要把零令牌服务公开到外网。

## 3. 在独立 Vue 3 宿主安装本地包

在自己的 Vue 3 + Vite 项目目录安装第 1 步打出的文件。下面的路径是示例，换成实际 `.tgz` 的绝对路径：

```bash
npm install "<源码目录>/ai-assistant-ui/ai-assistant-vue-1.0.1.tgz"
```

在已有 `vite.config.ts` 中加入开发代理（保留原有插件和其他代理）。浏览器继续请求同源的 `/ai-assistant`，由 Vite 转给本机服务：

```ts
server: {
  host: '127.0.0.1',
  proxy: {
    '/ai-assistant': { target: 'http://127.0.0.1:8090' },
  },
},
```

若 `8090` 被占用，换一个端口，并同时修改启动参数和代理的 `target`。

在 `main.ts` 中注册 SDK：

```ts
import { createApp } from 'vue'
import AiAssistant from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'
import App from './App.vue'

const app = createApp(App)
app.use(AiAssistant, { baseUrl: '/ai-assistant', locale: 'zh' })
app.mount('#app')
```

在 `App.vue` 中放置一个助手：

```vue
<script setup lang="ts">
import { AiAssistant } from '@ai-assistant/vue'
</script>

<template>
  <AiAssistant />
</template>
```

## 4. 发送并核对第一问

启动宿主开发服务器，打开本机页面，再打开助手输入“你好，请介绍一下这个系统。”。预期回复包含 `[DEMO MODE - deterministic local response, not real AI]` 和原问题。组件走流式端点 `/ai-assistant/stream`。也可在同一宿主用 SDK 直接发同步首问：

```ts
import { postChat, type ChatPayload } from '@ai-assistant/vue/core'

const payload: ChatPayload = { text: '你好，请介绍一下这个系统。', action: 'chat' }
const reply = await postChat('/ai-assistant', payload)
if (!reply.success) throw new Error(reply.error || '首问失败')
console.log(reply.result)
```

页面出现代理错误时，先检查 Service 的 `/ai-assistant/health`、Vite 代理地址与 `baseUrl`，不要为本地演示放宽公网 CORS。生产接入请看 [生产上线清单](./production-checklist)。

## 核对页面资料

在有正文的页面上输入“请分析当前页面，核对金额和人数”。第一次发送时请先看“本页资料”。点“附到本轮”后仍能移除，只有再次发送才会把核对后的文字随问题交给模型。点“不带资料”可只发问题。Demo 服务返回固定内容，适合核对发送过程。

为已有业务页面接入时，先指定允许分享的正文。以下示例只提供报销摘要，排除内部备注。选区不能为空。明确配置空数组可关闭页面正文提取，选择器没有匹配也不会扩大范围。

```html
<section id="expense-summary">
  <p>上海出差，2 人，住宿 3 晚，合计 1,800 元。</p>
  <p data-ai-private>内部备注，仅在本页查看。</p>
</section>
```

在 Vue 组件的 `<script setup lang="ts">` 内创建一个启动器。将业务按钮绑定到 `askAboutExpense`，避免与之前的悬浮实例重复挂载。

```ts
import { onBeforeUnmount } from 'vue'
import { createAssistantLauncher } from '@ai-assistant/vue/launcher'

const helper = createAssistantLauncher({
  baseUrl: '/ai-assistant',
  locale: 'zh',
  pageContextBlocks: [{ selector: '#expense-summary', label: '报销摘要' }],
})

function askAboutExpense() {
  return helper.openDraft('请分析当前页面，核对金额和人数')
}

onBeforeUnmount(() => helper.destroy())
```

`openDraft` 返回的布尔值表示是否放入了新草稿。已有文字、正在处理附件、登录身份改变等情况下可能返回 `false`。请保留用户已有的输入。涉及登录切换的页面应同步更新响应式 `scopeKey`，或销毁旧实例再创建。

普通问题默认不附加正文。设置 `pageContextMinUserChars` 可减少简短问题旁的入口。每块默认最多 3,000 个 UTF-16 单元，合计默认 6,000，界面最高 12,000。可分别用 `pageContextMaxCharsPerBlock` 和 `pageContextMaxTotalChars` 调低。启用 `smartPageContext` 时，已配置的正文还有余量才附上网站来源和页面标题。页面标题也可能含敏感信息。

用户可以先改写或移除待发送的文字。修改问题会清除选择。若确认或发送前正文或网址已变化，请重新核对。页面资料不会进入组件的持久化聊天记录。后端的日志、模型供应商的保留策略及宿主自定义存储需要单独管理。直接使用 HTTP 接口的宿主负责在传入 `pageContext` 前取得用户确认。

只想在本机查看页面时使用 `/page`。本地快照可能显示可见表单的值。“本页资料”提取正文时会跳过表单值、可编辑区、助手本身、带 `data-ai-private` 或 `data-ai-context-ignore` 的区域。若内容不应出现在浏览器中，服务端也应限制其返回。

## 只问这份资料

在知识库里打开“提问范围”，按文件名搜索，选中文件后核对版本。也可以在回答下方展开原文，点“只问这份”。切换文件会保留没发出的问题，按 Esc 可退出选择。想重新查整个集合时，点“恢复全部资料”。

如果宿主已有资料列表，可以给每份资料加一个提问按钮。下面的 Vue 组件可单独使用，无需再挂载前面的悬浮实例。请使用同一份源码构建的前后端，在服务端开启 `ai-assistant.knowledge.enabled`，配置私有存储、登录认证和问答模型。前面的免登录 Demo 不能读取私有资料。

```vue
<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { createAssistantLauncher, type DraftStatus, type KnowledgeDraftDocument } from '@ai-assistant/vue/launcher'

const baseUrl = '/ai-assistant'
const collection = 'travel'
const helper = createAssistantLauncher({ baseUrl, locale: 'zh', knowledge: { collection } })
const listAttrs = { 'aria-label': '差旅资料', 'data-ai-private': '' }
const files = shallowRef<KnowledgeDraftDocument[]>([])
const pending = shallowRef<AbortController>()
const status = ref('')
const messages: Record<DraftStatus, string> = {
  ready: '问题已放入草稿，请核对资料和问题后发送。',
  busy: '已保留原有输入，请先处理当前草稿或等待助手空闲。',
  invalid: '请检查问题、资料版本和集合，再重新选择。',
  cancelled: '已取消。',
  unavailable: '助手暂时打不开。再点一次文件按钮重试。仍失败时，请先保存页面内容再刷新。',
}

async function prepare(file?: KnowledgeDraftDocument) {
  if (pending.value) return
  const task = new AbortController()
  pending.value = task
  status.value = file ? '正在打开助手…' : '正在读取资料…'
  try {
    if (file) {
      const result = await helper.openKnowledgeDraftWithStatus(
        '2 人同行的上海住宿标准是多少？', file, task.signal,
      )
      if (!task.signal.aborted) status.value = messages[result]
      return
    }
    files.value = []
    const { listKnowledgeDocuments } = await import('@ai-assistant/vue/core')
    if (task.signal.aborted) return
    const rows = await listKnowledgeDocuments(baseUrl, collection, { signal: task.signal })
    if (task.signal.aborted) return
    files.value = rows
    status.value = rows.length ? '' : '当前没有可选资料。'
  } catch (error) {
    if (task.signal.aborted) return
    if (error instanceof Error && 'status' in error && (error.status === 401 || error.status === 403)) {
      files.value = []
      helper.close()
      status.value = '请重新确认登录和权限。'
    } else {
      status.value = file ? messages.unavailable : '暂时读不到资料，请点“读取或刷新差旅资料”重试。'
    }
  } finally {
    if (pending.value === task) pending.value = undefined
  }
}

function cancel() {
  pending.value?.abort()
  pending.value = undefined
  status.value = messages.cancelled
}

onBeforeUnmount(() => {
  cancel()
  helper.destroy()
})
</script>

<template>
  <section v-bind="listAttrs">
    <button type="button" :disabled="!!pending" @click="prepare()">读取或刷新差旅资料</button>
    <button v-if="pending" type="button" @click="cancel">取消</button>
    <p role="status">{{ status }}</p>
    <button v-for="file in files" :key="file.id" type="button" :disabled="!!pending" @click="prepare(file)">
      问这份 · {{ file.sourceName }} · v{{ file.version }} · {{ file.id.slice(-8) }}
    </button>
  </section>
</template>
```

用列表中同一行的 `id` 和 `version` 限定范围，`sourceName` 用于显示，`collection` 必须与启动器一致。`openKnowledgeDraftWithStatus(text, source, signal?)` 和普通聊天的 `openDraftWithStatus(text, signal?)` 都返回 `Promise<DraftStatus>`。只有 `ready` 表示已放入草稿，**用户核对后点发送才会提问**。原来的 `openKnowledgeDraft(text, source)` 和 `openDraft(text)` 仍可用，仅在 `ready` 时返回 `true`。

取消预填只中止本次等待，不会关闭已有编辑器或清除输入。下载中的资源可能继续加载。重试时使用新的 `AbortController`，不要自动改查全部资料或代发问题。

登录或租户变化时，让宿主卸载此组件，清空旧列表，再为新身份挂载。可用随登录变化的非敏感值作为组件的 `:key`。服务端对每次请求重新鉴权。详见[指定资料问答的接口和错误处理](../api/reference#指定资料问答)。

## 已有 Spring Boot 后端或已核验的内部包

- **已有 Spring Boot 3 Servlet Web 宿主**：宿主需显式依赖 `spring-boot-starter-web`，以及提供 `WebClient` 的 `spring-boot-starter-webflux` 或等效依赖。两项对 SDK 都是可选依赖，不会由 Starter 自动带入；只有 Servlet Web 依赖时，`WebClient` 缺失会让自动配置不生效。两者并存时，Spring Boot 默认仍按 Servlet Web 启动。以 [`ai-assistant-demo/pom.xml`](https://github.com/Hou-mingyuan/ai-assistant-sdk/blob/main/ai-assistant-demo/pom.xml) 的版本管理为参考（Boot `3.5.16`、Spring Framework `6.2.19-ltslab.1`，及其中的 Netty/Jackson 等版本配置）；使用 Boot 父 POM 时设置 `spring-framework.version`，自行导入 BOM 时在 Boot BOM 前导入对应 Framework BOM。先按第 1 步安装回移补丁，再在相同源码运行 `mvn -B -pl ai-assistant-server -am -DskipTests install`，将 Starter 安装到本机 Maven 仓库。宿主添加 `com.aiassistant:ai-assistant-spring-boot-starter` 并使用刚安装的版本，这不是发布。启用 `ai-assistant.provider: demo` 后，前端走相同路径。
- **已有获准使用的组织注册表**：先在指定仓库核实实际可用的 `@ai-assistant/vue` 和 Starter 坐标及版本，再按组织配置安装已验证的包。内部包、Git 提交和公共仓库上的制品不能相互替代；公共仓库查不到时，用上面的源码路径，不要把同名同版本包视作含有主干修复。

更多选项：[配置说明](./configuration) · [部署路径检查清单](./deployment-checklists) · [独立服务部署](./standalone-service) · [聊天 API](../api/chat) · [REST API 参考](../api/reference)。
