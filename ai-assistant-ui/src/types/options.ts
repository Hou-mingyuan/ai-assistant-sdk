import type { PageContextBlock } from '../utils/pageContextDom';
import type { FormAutoFillOptions } from '../composables/useFormAutoFill';
import type { EdgeDockStyle } from '../composables/useEdgeDockStyle';

export interface AiAssistantOptions {
  baseUrl?: string;
  primaryColor?: string;
  position?: 'bottom-right' | 'bottom-left' | 'top-right' | 'top-left';
  /** 默认侧边隐藏样式（用户可在面板设置内切换）。 */
  edgeDockStyle?: EdgeDockStyle;
  theme?: 'light' | 'dark' | 'auto';
  /** Opt in to browser storage of sessions and recalled prompts. Defaults to
   * memory only. Account-bound widgets never use shared browser history. */
  persistHistory?: boolean;
  /** 是否持久化悬浮球位置与贴边状态（localStorage），默认 true */
  persistFabPosition?: boolean;
  /** 是否记住面板开合 / 展开 / 自定义尺寸（localStorage），刷新页面后恢复，默认 true */
  persistPanelState?: boolean;
  /** 面板记忆的 localStorage key，默认 `ai-assistant-panel-v1` */
  panelStateStorageKey?: string;
  locale?: 'en' | 'zh' | 'ja' | 'ko';
  accessToken?: string;
  /** Non-secret login boundary for cookie-based hosts. Rotate on account changes.
   * It is never sent to the server and grants no permissions. */
  scopeKey?: string;
  /**
   * Opt in to a separate, memory-only private knowledge view. The host resolves
   * permissions on each request. Change scopeKey on sign-out or account switch
   * when keeping a reactive options object mounted. Never put credentials there.
   */
  knowledge?: { collection?: string; label?: string; scopeKey?: string };
  /** Optional tenant partition sent as the validated `X-Tenant-Id` header. */
  tenantId?: string;
  /** 与 @error 事件并行，便于接入监控/日志 */
  onAssistantError?: (payload: { source: string; message: string }) => void;
  /** 对话模式下可选：快捷短语（点击填入输入框，不自动发送） */
  quickPrompts?: { label: string; text: string }[];
  /**
   * 若提供，代码块旁显示「IDE」按钮，由宿主实现（如 vscode://、cursor:// 或自定义协议）。
   */
  openCodeInIde?: (payload: { code: string; language?: string }) => void;
  /**
   * 全局键盘快捷键，按下后切换面板开关。默认 'Ctrl+/' (Windows/Linux) 或 'Meta+/' (Mac)。
   * 设为 false 可禁用。
   */
  toggleShortcut?: string | false;
  /**
   * 为 true 时，`app.use` 后在 `document.body` 末尾自动再挂载一棵 Vue 应用实例（仅含助手）。
   * 无需在根组件模板里写 `<AiAssistant />`；若已手动放置组件，请勿开启，以免重复。
   */
  autoMountToBody?: boolean;
  /**
   * 会话在内存中最多保留的消息条数（含 user/assistant），超出则丢弃最前面的消息，降低长页面 OOM 风险。
   * 默认 200；设为 0 表示不截断（长会话慎用）。
   */
  maxMessagesInMemory?: number;
  /**
   * 已保留消息的 content 与 contentArchive 合计上限（UTF-16 单元）。先移除最早的消息，
   * 最后一条仍超限时截短。截短的回答不能填表或用于追问。流式接收期间可暂时超限。
   * 默认 4_000_000；0 表示不限制。
   */
  maxTotalCharsInMemory?: number;
  /**
   * 用户单次发送的正文最大字符。超长时保留草稿，缩短后可发送。默认 120000，0 不限制。
   */
  maxUserMessageChars?: number;
  /** Completed text exchanges to send as ordinary history, in UTF-16 units.
   * Up to six complete pairs and 48,000 units by default. Set to 0 to omit history and session ID. */
  maxHistoryChars?: number;
  /** 为 false 时隐藏对话模式下的模型下拉 */
  showModelPicker?: boolean;
  /** 记住所选模型的 localStorage key，默认 `ai-assistant-selected-model` */
  selectedModelStorageKey?: string;
  /**
   * Host-provided model name patterns that should be treated as vision-capable
   * when the user sends image attachments. Built-in patterns cover common
   * OpenAI / Claude / Gemini / Qwen-VL style names; this extends them.
   */
  visionCapableModels?: RegExp[];
  /**
   * 候选页面正文区域。由用户查看、编辑并确认后才附到本轮对话。
   * 只读取可见正文。排除表单值和 data-ai-private 等私密区域。指定范围为空时不会改读整页。
   */
  pageContextBlocks?: PageContextBlock[];
  /**
   * 指定正文区域后，空间足够时在正文末尾加上网站来源和页面标题。网址省略路径、查询参数和片段。默认 false。
   */
  smartPageContext?: boolean;
  /**
   * 对普通提问显示页面资料入口的最短字符数。默认 0。明确要求分析页面时仍需核对。
   */
  pageContextMinUserChars?: number;
  /** 每个 block 最大采集字符，默认 3000 */
  pageContextMaxCharsPerBlock?: number;
  /** 所有 block 合计最大字符，默认 6000 */
  pageContextMaxTotalChars?: number;
  /**
   * 长会话虚拟滚动（实验性，opt-in）。
   *
   * - `false` / `undefined` (默认)：保持现有 `MAX_RENDERED_MESSAGES = 60` 折叠
   *   机制，**不启用**虚拟窗口；
   * - `true`：启用，threshold 默认 60、estimatedItemHeight 默认 90px；
   * - 对象：可定制 `threshold`（启用阈值条数）与 `estimatedItemHeight`
   *   （未真实测量时的每条消息高度估算）。
   *
   * 启用后只渲染当前 viewport 附近 ±overscan 条消息，其余通过 spacer div
   * 撑开高度；与 `useSessionSearch` 的折叠机制兼容（`messageCount` 走
   * displayedMessages.length）。
   */
  virtualScroll?: boolean | { threshold?: number; estimatedItemHeight?: number };
  /**
   * L1 Phase 1: 表单自动填充。把剪贴板里的「键:值」对（A: 234 / B: 1234）
   * 解析后自动填入页面表单字段。
   *
   * - `false` / `undefined`（默认）：关闭，不挂载相关 UI 与监听
   * - `true`：开启，全部用默认值（autoDetectPaste=true、扫整个 body、
   *   不开 LLM 兜底）
   * - 对象：精细配置
   *
   * 用法：
   * - 用户在助手输入框 Ctrl+V 粘贴「key: value\nkey: value」时自动弹出预览
   * - 或者在助手输入框输入 `/fill` 选中后从当前输入框或剪贴板手动触发
   */
  formAutoFill?: boolean | FormAutoFillOptions;
}
