import { createApp } from "vue";
import { createAssistantLauncher } from "@ai-assistant/vue/launcher";
import type { AiAssistantOptions } from "@ai-assistant/vue/core";
import App from "./App.vue";

const assistantOptions: AiAssistantOptions = {
  baseUrl: import.meta.env.VITE_AI_ASSISTANT_BASE_URL || "/ai-assistant",
  accessToken: import.meta.env.VITE_AI_ASSISTANT_ACCESS_TOKEN || undefined,
  primaryColor: "#2457d6",
  position: "bottom-right",
  locale: "zh",
  theme: "light",
  /** 只采集说明正文，不含同级的悬浮球 DOM；与 collectPageContextText 内去助手克隆逻辑叠加 */
  pageContextBlocks: [
    { selector: ".demo-assistant-page-context", label: "当前演示页" },
  ],
  smartPageContext: true,
  pageContextMinUserChars: 6,
  /* L1: form auto-fill — 粘贴键值对到助手输入框，自动填入页面表单 */
  formAutoFill: {
    autoDetectPaste: true,
    allowLlmFallback: true,
    autoDetectMinPairs: 2,
    // 演示页里有「客户/客户姓名」之类，加几条业务别名让匹配更容易命中
    synonyms: {
      proj: ["项目", "项目名", "project"],
      contract: ["合同", "合同号", "合同编号"],
    },
    // Phase 2: 启用表格批量填入。页面用 `data-ai-fillable-row` 标记每行
    tableMode: true,
  },
};

const launcher = createAssistantLauncher(assistantOptions);
createApp(App, { launcher }).mount("#app");
