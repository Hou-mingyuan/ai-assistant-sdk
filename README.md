# AI Assistant SDK

把 AI 小助手嵌入业务系统，让用户在当前页面提问、分析附件、预览表单填充，或用中文查询 PostgreSQL 业务数据。前端提供 Vue 3 悬浮组件及 Web Component；后端可嵌入 Java 21 / Spring Boot 3 项目，也可作为独立 HTTP 服务部署。

[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](./LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-6DB33F.svg?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Vue](https://img.shields.io/badge/Vue-3.x-42B883.svg?logo=vuedotjs&logoColor=white)](https://vuejs.org/)
[![CI](https://github.com/Hou-mingyuan/ai-assistant-sdk/actions/workflows/ci.yml/badge.svg)](https://github.com/Hou-mingyuan/ai-assistant-sdk/actions)

[English](./README_EN.md) · [Releases 下载](https://github.com/Hou-mingyuan/ai-assistant-sdk/releases) · [快速开始](docs/guide/quick-start.md) · [能力矩阵](docs/CAPABILITY-MATRIX.md) · [API](docs/api/index.md) · [部署](DEPLOYMENT.md) · [安全](SECURITY.md) · [性能](PERFORMANCE.md)

## 换台电脑零配置快速体验

| 方式 | 适用环境 | 启动步骤 |
| :--- | :--- | :--- |
| **绿色免编译单文件包（推荐）** | 任意装有 **Java 21** 的 Windows / macOS / Linux（无需 Docker、无需 Node） | 从 [**GitHub Releases**](https://github.com/Hou-mingyuan/ai-assistant-sdk/releases) 下载 `ai-assistant-demo-*-portable.zip` 解压，Windows 双击 `一键启动.bat`（macOS/Linux 执行 `./start.sh`），浏览器打开 `http://127.0.0.1:8080/` |
| **Docker 完整 Playground** | 任意装有 **Docker Desktop** 的电脑 | 克隆仓库后 Windows 双击 [`scripts/一键Hub演示.bat`](scripts/一键Hub演示.bat)（或执行 `docker compose -f docker-compose.demo.yml up -d --build`），打开 `http://localhost:3000/` |

> 两种方式均默认启用**零密钥 Demo 模式**（无需提前申请 API Key 即可体验完整聊天、SSE 流式回复与界面交互）；在右下角小助手设置里填入任意 OpenAI 兼容地址与 Key 即可切为真实大模型。

### 最新交互与易用性亮点

- **克制外观与同心圆角主题色卡**：保留原版极简质感与 `Pulse #075985` 预设，支持常显名称、暗色高对比双环与 `Arrow / Home / End` 方向键切换；边缘停靠提供 6 种样式（含 `N / 6` 计数与键盘导航）。
- **直观的供应商配置与连接诊断**：协议切换采用均衡 2×2 网格，四段分组（身份与协议 / 端点与密钥 / 转发路由 / 模型列表）、等宽输入、脱敏密钥状态徽标与顶部结构化诊断条（失败支持一键重试，绝不回显明文密钥）。
- **透明的上下文核对与表单预览**：支持页面/历史上下文透明审阅（`tabular-nums` 计数 + `Esc` 收起）、表单填充「先预览确认再写入、15 秒一键撤销」、以及会话抽屉与标签栏全键盘导航。

![在项目笔记旁提炼要点，回答下方可继续追问或整理成表格。图中使用本地构建与模拟数据。](docs/assets/assistant-conversation.png)

**从一段笔记开始。** 点击悬浮按钮，或聚焦按钮后按 Enter。粘贴笔记，选择“提炼要点”或“润色文字”，检查草稿再发送。切换指令会保留原文。回答后可选“更简洁”“整理成表格”或“列出下一步”。快捷指令不会自动发送。宿主配置的 `quickPrompts` 优先显示。

修改查库条件或编写知识库问题时，可以点回业务页面核对内容。未发送的编辑保留在当前面板内，宿主输入框里的 Esc、清空和新建快捷键不会操作助手。回到查库编辑框按 Esc 会取消修改。主动关闭面板或切换登录身份会清除这些临时编辑。全局打开和关闭快捷键由 `toggleShortcut` 控制。

面板随内容增高，手机上可展开全屏。上翻时会暂停跟随，回到底部或发送新问题后恢复。Shift+Enter 换行，Esc 逐层收起。附件和填表仍从输入框左下角的加号进入。

这组变化需从当前源码构建，不代表 npm 已发布。此阶段本地通过 703 项前端测试、23 项 Chromium 交互测试和独立安装包严格 TypeScript 检查。交互测试使用模拟接口，尚未验证真实模型效果或手机真机键盘。

### 回答中断时如何核对金额

例如，助手刚显示“预算 503”就断开了连接。气泡会保留已经显示的文字并提示中断。点“重试”后，等完整回答显示“预算 503.01 元”，再点“填表”核对预览。确认前表单保持原样。主动停止的回答也会标明状态。普通聊天和附件问答都禁止用中断或停止的回答填表，下一问会跳过这些内容。

- **重试和追问**　已经显示正文后，组件不会自动改用另一条通道重发。只有思考过程、工具记录或空白时，不触发成功回调。重新生成或编辑重发后，会话与旧的服务端记忆脱离，后续只携带符合条件的历史。
- **本地保存**　默认只在内存中保留会话、标题和输入历史。可用 `persistHistory` 显式开启浏览器保存，绑定身份的组件仍使用内存。默认最多保留 200 条消息，正文和归档合计上限为 4,000,000 个 UTF-16 单元。可分别设置 `maxMessagesInMemory` 和 `maxTotalCharsInMemory`，设为 0 关闭对应限制。最末一条回答仍超限时，界面提示“内容已截短”，不能填表或自动带入追问。此时宿主的 `@response` 仍能收到完整正文。
- **模型协议**　显式错误、已识别的长度限制和不完整的流事件会阻止正常完成。部分兼容接口允许在完整事件后直接关闭连接。若上游在这个位置静默提前断开，接收端无法仅凭连接关闭判断是否缺字。接入方应返回明确的结束状态和错误信息。

这些变化适用于从当前源码构建的 SDK。本地模拟接口可以复验停止、重试与预览确认，无法衡量真实模型答题准确率。见 [回答完整性测试](e2e/tests/answer-integrity.spec.ts) 和 [中断恢复测试](e2e/tests/answer-recovery.spec.ts)。

### 追问时先核对上下文

普通聊天中，先发“2 人去上海出差 4 天 3 晚，按 2025-07-01 的标准怎么算住宿费？”，再输入“那餐补呢？”。展开输入框下方的“引用最近 N 轮”，可在发送前核对实际附带的问答。按 Esc 收起，草稿会保留。原问题里的人数、日期和小数会原样传入历史，模型对条件的理解仍需核对。

选择“单独提问”时，本轮不发送聊天历史或会话编号，后续问题也不会引用该轮。它仍显示在对话中，本轮附件和用户确认的页面资料按各自的选择发送。需要切换整个话题时，请使用“新对话”。重新生成或编辑后重发都沿用该问题的选择，不会捎上输入框中待发送的另一份文件。

点击“编辑”后，光标会移到原问题末尾。即使较早的消息被移除，编辑框仍跟随原问题。若清空会话、重新生成或内存限制使原问题消失，编辑框会关闭。此时再确认旧编辑也不会上传新问题的附件。

只引用当前会话中最近 6 轮完整的普通文字问答，合计最多 48,000 个 UTF-16 单元。超出时从最早的整轮开始省略。达不到一整轮时会提示补充条件。可用 `maxHistoryChars` 调低上限，设为 `0` 可同时关闭自动引用和会话编号。若服务端设了更小的历史预算，请同步降低客户端上限。输入超过 `maxUserMessageChars` 会阻止发送，避免末尾条件被截去。

预览展示从客户端发往后端的文本。后端向模型提交前，会按当前服务的配置对历史逐条脱敏。浏览器直连模型时不会经过后端过滤。知识库审核使用的内部编号会避开易被误判为手机号的连续数字，真实内容仍按原规则脱敏和核验。

查库、私有知识问答、附件问答、本地页面快照和失败或取消的回答不会自动进入普通对话历史。查库请用“修改条件”，知识问题请在知识库面板中继续追问。开发者可直接接入 [Java 与 Vue 的多轮 API](#java-与-vue-的多轮-api)。

本阶段本地验证通过 1,149 项 Vue 测试、53 项 Chromium 测试和 8 项独立 Playground 测试。Java 全模块通过 2,527 项，4 项 Redis 跨副本测试因缺少 Docker 跳过。[多轮接入检查](e2e/conversation/README.md)在本地模型入口逐条比对 40 个请求，覆盖两种客户端与两种后端、普通和流式问答、历史脱敏、单独提问、超过六轮及清空。固定回复仅验证链路，无法据此判断真实模型是否答对。

### 让用户决定本轮可以看哪些页面资料

在有正文的页面输入“请分析当前页面，核对金额和人数”。第一次按发送会打开“本页资料”，问题仍在输入框里。先删掉不需要的文字，点“附到本轮”，再按发送。也可以点“不带资料”只发问题。普通提问默认不附页面文字。

- **金额变了怎么办？** 在核对或发送时，若网址或候选正文已变，会请用户重新核对。改写问题会清除上一次选择。重新生成涉及页面的回答，需要再次确认。切换登录身份时要同步更新 `scopeKey`。
- **会记住哪些内容？** 带页面资料的问答仅显示在当前内存会话里，不写入组件的本地聊天记录，也不自动带入下一问。本轮仍可引用已选中的普通聊天历史。选择“单独提问”可以一并关闭历史。界面不会为本轮启动联网搜索和链接预览。
- **只想自己查看？** 输入 `/page` 查看本机生成的页面快照。快照可能包含可见表单的值，不会作为问题发往模型。共享屏幕时请留意。发给模型的“本页资料”排除表单值、可编辑区域、常见隐藏内容和助手自身。
- **谁能看到？** 浏览器直连会把核对后的文字直接交给模型服务。使用助手后端时，后端会按配置处理敏感信息，并将页面文字作为待分析资料传入模型。请把机密内容排除在选区之外，并在服务端继续检查权限和每次写入的授权。

升级时请检查 `pageContextBlocks`。配置现在只提供候选范围，用户确认后才会附上。指定范围为空、选择器无效或匹配不到时，不会改读其他区域。没有配置时，明确要求分析页面才提示核对，优先使用主内容区。宿主可以用 `data-ai-private` 或 `data-ai-context-ignore` 排除整个区域。见[接入示例](docs/guide/quick-start.md#核对页面资料)和[可运行页面](e2e/page-review.html)。

本轮从同一份源码重新构建，Vue 安装包两次校验值一致。Java 2,732 项、Vue 1,302 项、独立 Playground 15 项、Chromium 59 项通过。另用打包后的组件检查 10 种应排除内容，候选正文都没有带出这些标记。浏览器覆盖 320、390 和 1,220 像素视口下的核对与发送，及正文变化、取消、保留草稿等场景。测试使用本地回复和合成数据，未测手机真机、特定企业权限配置或实际模型质量。

## 小助手能做什么

| 在业务页面里 | 用法 |
| --- | --- |
| 对话与模型切换 | 在设置中配置供应商及可用模型，从输入框右侧选择本次对话的模型。支持推理强度的模型可在发送前调节档位。 |
| 文件与图片问答 | 从输入框的加号添加 PDF、Word、Excel 或文本文件，再针对内容提问。分析图片时选择支持视觉输入的模型。 |
| 表单填充 | 宿主开启填表后，可从加号进入填表，预览字段映射、确认填入，也可撤销。 |
| PostgreSQL 只读查库 | 管理员配置只读连接后，发送 `查库` 查看授权表、字段及外键。发送 `查库：按客户汇总已支付订单的金额` 这类问题，可跨表查询并得到中文表头的结果。SQL 与绑定参数不会出现在聊天中。 |

数据库账号的 SELECT 权限是上限；查库默认还要通过应用层的表、列和行范围授权。只配置数据库连接的旧接入会收到权限拒绝，请按下方配置说明迁移。独立服务内置 PostgreSQL JDBC 驱动，Starter 接入方需在宿主添加驱动。[查库配置](docs/guide/configuration.md#postgresql-只读查库) · [十张关联表的示例库](ai-assistant-demo/examples/postgres/shop.sql)

本文对应 `main` 分支，仓库当前版本标识为 `1.0.1`。需要使用上面的最新改动时，请使用包含这些改动的源码或构建产物。

### 只看合计过线的订单

试问“查库：按订单计算净收款，只列出合计超过 100.06 元的订单号，按净收款从高到低排序”。如果一笔订单收了 80.02 元和 30.05 元，又退了 10 元，净收款是 100.07 元。这笔订单符合条件。把门槛调到 100.08 元就不符合。

助手可以用有权限查看的统计值筛选、排序，结果只展示用户要求的字段。单笔金额和订单合计分开处理。转账系统的退款符号、取消状态和币种需要按宿主口径核对。见[接入说明与查询结构](docs/guide/configuration.md#先筛记录还是先求合计)。

本轮用临时 PostgreSQL 走过一次普通查询和一次流式查询。测试中能看到合计 100.07 元的账号，在两个门槛下分别得到 1 条、0 条订单记录，结果表没有多出金额列。另一个账号的请求在生成查询前被拒绝。测试给定了规划步骤，不能据此推算自然语言问答准确率。

### 核对多表金额与单数

在已授权的订单、明细和收款表上，试问“查库：仅统计有明细且有收款的订单，分别列出订单总额、明细合计、净收款和订单数”。要保留未收款订单，请在问题里明确说明。查询会按完整外键分别汇总可见的明细和收款，再与订单关联。若合并多表后计数对象不明，请在原问题中写清按订单、商品明细还是收款记录计数，重新发送完整问题。

| 隔离 PostgreSQL 合成示例 | 订单金额 | 明细金额 | 净收款 | 订单数 |
| --- | ---: | ---: | ---: | ---: |
| 旧版直接连接 2 条明细和 3 笔收退款 | 720.42 | 360.21 | 200.14 | 6 |
| 当前源码构建，分别汇总后关联 | 120.07 | 120.07 | 100.07 | 1 |

本地验证使用固定规划器与真实 JDBC。普通和流式问答得到相同结果，权限外和传统继承表的合成记录均未混入。用 [隔离检查脚本](e2e/scoped-db-migration/verify.py) 可复跑，参数与授权要求见[查库配置](docs/guide/configuration.md#在隔离环境核对升级)。全模块通过 2,506 项 Java 测试，另 4 项 Redis 跨副本测试因缺少 Docker 跳过。此功能尚未发布，以上结果不代表真实模型或业务准确率。

支持按已授权的直属子表汇总。收退款示例使用同一币种的带符号金额。跨币种、退款记账方式和时间范围应先明确，不会自动换汇。纠正可能重复计数的联表计划时，若无法保留筛选、匹配关系和统计对象，小助手会先澄清。

### 表格与明细核对、条件修改及身份隔离

查库返回的整张 Markdown 表格结果会以独立数据视图呈现（纯文本节点解析、不走 HTML 渲染，避免 JS 浮点舍入改变金额或前导零），支持在“表格 / 明细”间切换、超过 5 行时按关键字本地查找与翻页，并在点击“修改条件”时用独立编辑栏替换底部输入框，确认后才重新发起查询；普通对话不会混入或持久化查库结果。

- **边界与隔离**：切换账号、`baseUrl`、`token`、`tenantId`、`knowledge.scopeKey` 或触发 `pagehide` 时清空私有查库结果并中断在途流；关闭后台会话标签不再覆盖当前内存回合；请求绑定发起时的会话与消息对象，迟到的流式/文件回复在身份变化后丢弃。页面上下文提取（`pageContextDom` / `pageSnapshotDom`）排除助手自身区域。
- **验证结果（本地源码构建，未发布 npm/Maven 包）**：`vitest` **72 个文件 / 1,078 项通过**（语句 98.5%、分支 96.65%），ESLint 0 errors（保留 `DirectProviderPanel.vue` 既有长度警告 1 条），`vue-tsc` 声明与独立包 24 导出路径 / 8 入口严格类型检查通过，Playwright 浏览器测试 **38/38** 通过（含 360px 与 1280px 下的 `database-result.spec.ts`），离线打包示例在桌面、手机、320px 小屏及深色模式下通过零溢出与遮挡检查（修复了旧版桌面表格顶部裁切与修改条件时底部发送区被挤出视口的问题）。
- **限制**：`ai-assistant-wc.mjs` 相对基线仍有 `+0.17 KB (+13.6%)` 的体积提示（总 gzip 体积 `-10.5%`）；以上为本地构建与模拟数据验证，不代表真实模型、业务数据或已发布包验收。

### 制度日期和数量分开核对

在知识库面板输入“周一到周五，14日内报销，2人同行，3天2晚的住宿费按1.5倍核算”。即使日历里留有旧日期，小助手也会先清空旧日期、保留其他条件，等你明确一个制度适用日再检索。生成和审核两步使用相同的条件。选择日期不会自动发送。

这一规则也覆盖“7 月 1 日至次月 3 日”“近半年”“昨天下午到今天上午”和“今年元旦至今”等范围。不会自动推算节假日日期。“每周一至周五的考勤规定”“1 号到 3 号楼”和带单位的小数按业务条件处理。紧接月份的“7月1-3人出差”会保留“1-3人出差”，再请你确认日期。

如果只追问“那上个月呢？”，面板会保留上一条有来源的问题供核对，清空原适用日，等待你选日并再次发送。上一问没有有效依据、限定了生效年份，或这次已经输入新主题时，不会自动复制旧问题。跨账号或退出知识库后不会延续原来的主题。

[独立运行日期检查](e2e/knowledge-time/README.md)只需 JDK 21 和待核对的 Starter JAR。使用同一组 322 个合成短语，对照 480ee4d 和本版的本地构建。以下数字是不符合预期的组合数量，每种句式和旧日期状态不单算业务样本。

| 验证项 | 组合数 | 480ee4d | 本阶段 |
| --- | ---: | ---: | ---: |
| 范围先澄清，确认单日后保留主题 | 1,377 | 549 | 0 |
| 单日之后完整保留数量条件 | 345 | 84 | 0 |
| 排班、房号、带单位的数字和标题保留原文 | 54 | 7 | 0 |

本地另通过 2,659 项 Java 测试、1,151 项 Vue 测试、53 项 Chromium 测试与 8 项独立 Playground 测试。4 项 Redis 跨副本测试因缺少 Docker 跳过。测试用的是合成资料和本地模拟模型。此规则覆盖常见中文日期表达，不保证识别任意方言、特殊日历或未声明的企业日期口径。

### 在共享设备上切换账号

使用同一个浏览器交接工作时，请在挂载前设置 [登录范围](#切换账号和停止请求)。切换后小助手会开启新对话，清空旧草稿和附件，并撤销尚未执行的填表确认。已写入业务页面的值由宿主处理。停止上传或查询后可以立即提新问题，上一轮的迟到回复不会替换新结果。

本阶段本地通过 Vue 1,110 项、Chromium 46 项和独立 Playground 8 项测试。Java 全模块 2,506 项通过，另有 4 项 Redis 跨副本测试因缺少 Docker 跳过。源码和独立安装包都启用严格 TypeScript 检查。干净目录重建得到相同的 Vue 包摘要。复测覆盖宿主按钮立即重开面板、减少动态效果时切换窄屏和冷启动登录隔离。使用合成数据与本地模拟服务，未验证真实业务准确率、手机真机或生产环境。

### 服务端如何区分账号

会话列表和对话记忆使用宿主验证的用户身份。共享的服务令牌、IP、`X-User-Id`、前端 `scopeKey` 和客户端会话编号都不能单独代表一个人。普通问答在没有个人身份时仍可使用。浏览器或 Java SDK 主动提交的本轮历史仍按原规则发送。

| 场景 | 服务端行为 | 用户可以怎么做 |
| --- | --- | --- |
| 已验证账号，使用服务端配置的模型 | 按租户、用户和会话编号读写记忆 | 同一账号继续追问 |
| 没有可确认的个人身份 | 普通聊天不读写服务端记忆，保存会话接口返回 401 | 继续临时问答，登录后再保存 |
| 租户信息冲突 | 不加载记忆，保存会话接口返回 403 | 核对登录账号与所属组织 |
| 会话不存在或属于其他账号 | 按编号读写均返回 404 | 返回当前账号的会话列表 |
| 逐次指定模型服务地址 | 不向该地址附加宿主的会话记忆 | 在发送前核对本轮选中的上下文 |
| 自动装配的 Redis 会话存储不可用 | 返回 503，保留重试机会 | 保留本地草稿，恢复后确认再保存 |

**已有系统升级。** 接入 `/sessions` 前请确保登录成功后能取到服务端 `Principal`。多租户系统请同时提供已验证的租户。旧版按令牌、IP 或原始会话编号保存的数据不自动合并到新账号。只有能核实归属的旧记录才适合迁移。回退旧版前，先在网关停用共享凭据下的会话存取，并隔离旧记忆存储。[身份接入和错误处理](docs/api/index.md#会话) · [多副本验证](docs/guide/multi-replica-runbook.md)

本阶段 Java 全模块通过 2,729 项，0 跳过。其中 5 项使用临时 Redis 7 和独立连接验证跨副本行为。另通过 1,222 项 Vue 测试、8 项独立 Playground 测试、53 项 Chromium 测试和 27 项接口检查。严格 TypeScript 检查通过，独立目录重建生成相同的 Vue 包。两种应用各拒绝 5 个缺少个人身份的会话请求，随后 Java 和 Vue 的普通对话仍完成 40 次模型入参核对。使用合成账号和本地服务，未连接生产系统。

## 先选接入路径

| 路径 | 业务项目需要改什么 | 示例入口 |
| --- | --- | --- |
| Spring Boot Starter | 后端引入 Starter，将助手接口纳入现有登录鉴权；前端挂载组件。聊天、流式响应和文件接口由 Starter 注册。 | [Spring Boot 宿主示例](ai-assistant-demo) |
| 独立服务 | 部署助手服务，在业务网关将 `/ai-assistant/*` 转发到该服务，并对接现有登录鉴权；前端挂载同一个组件。 | [Docker Compose 部署](#零密钥一键启动) |

两条路径共用同一套 REST/SSE 接口。将前端的 `baseUrl` 设为浏览器可访问的助手接口前缀。使用网关时，应支持 SSE 流式转发。[Vue 3 接入代码](#vue-3-与-web-component)

## 零密钥一键启动

要求：Docker Engine/Desktop + Compose v2；执行自动验收还需要 Node.js 22。默认无需账号，也无需外部模型 Key。

支持 Windows 11、Linux 和 macOS；主机至少需要 2 个 CPU、4 GB 可用内存和 6 GB 可用磁盘。

Windows：

```bat
copy .env.example .env
docker compose up -d --build
node scripts\smoke-zero-key.mjs http://localhost:8080/ai-assistant
```

Linux / macOS：

```bash
cp .env.example .env
docker compose up -d --build
node scripts/smoke-zero-key.mjs http://localhost:8080/ai-assistant
```

`.env.example` 默认选择确定性的 `demo` Provider。它会走完整 HTTP/SSE 链路，但不访问外部模型：

- `/health` 返回 `status=running`、`mode=demo`、`mock=true`。
- `/chat` 和 `/stream` 返回明确的 Demo 标识，响应元数据包含 `provider=demo`。
- Demo 输出只用于零密钥演示和回归测试，不能当作真实 AI 效果。

启动后：

```text
GET  http://localhost:8080/ai-assistant/health
POST http://localhost:8080/ai-assistant/chat
POST http://localhost:8080/ai-assistant/stream
GET  http://localhost:8080/actuator/health/liveness
```

停止服务：

```bash
docker compose down
```

## Playground

Playground 将独立服务、Vue 组件和真实 SSE 请求串成一条演示链路：

```powershell
# Windows
.\scripts\demo-standalone.ps1
```

```bash
# Linux / macOS
./scripts/demo-standalone.sh
```

打开 `http://localhost:3000/`。页面会显示当前是 Demo 还是真实 Provider，并提供对话和表单填充演示。完整步骤见[演示指南](docs/DEMO.md)。

### 从源码验证 Playground 首问

在仓库根目录运行以下命令，先生成本地 Vue 包的运行时文件和类型声明。

```bash
cd ai-assistant-ui
npm ci
npm run build:lib
npm run build:types
cd ../ai-assistant-vue-playground
npm ci
npm run typecheck
npm test
npm run build
```

示例用 `@ai-assistant/vue/launcher` 按需打开助手。鼠标停留或键盘聚焦时可提前加载资源，省流量模式下跳过。加载较慢时可以取消，失败后可重试。
如需手动试用，先启动本机 Demo 后端，再在 Playground 目录运行 `npm run dev`。
打开 `http://localhost:5173/`，点击悬浮球并发送“你好”。默认代理指向 `http://localhost:8080`，可通过 `VITE_AI_ASSISTANT_PROXY_TARGET` 指定其他本地地址。

示例先于外层测试项目安装依赖，分别严格检查应用、Vite 与 Vitest 配置。
首问测试在 jsdom 中模拟浏览器通过前进后退缓存恢复页面，验证原输入框仍可用、只发出一次请求且显示模拟 SSE 答复。
它不验证真实浏览器是否启用缓存，也不衡量模型回答质量。

### 等用户需要时再打开

如果页面已有 Vue 3 和 Vite，可以只接入启动器。启动器按需加载组件和样式，无需再静态导入 `core` 或 `style.css`。安装本地 `.tgz` 后，在组件里使用下面的示例。

```vue
<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { createAssistantLauncher } from '@ai-assistant/vue/launcher'

const helper = createAssistantLauncher({ baseUrl: '/ai-assistant', locale: 'zh' })
const busy = ref(false)
const error = ref(false)
let attempt = 0

async function open() {
  if (busy.value) return
  const current = ++attempt
  busy.value = true
  error.value = false
  const opened = await helper.open()
  if (current !== attempt) return
  busy.value = false
  error.value = !opened
}
function cancel() {
  attempt++
  helper.close()
  busy.value = false
}
onBeforeUnmount(() => helper.destroy())
</script>

<template>
  <button type="button" :disabled="busy" @click="open">
    {{ busy ? '正在打开…' : error ? '重新打开' : '问小助手' }}
  </button>
  <button v-if="busy" type="button" @click="cancel">取消</button>
  <span v-if="error" role="status">未能打开。如重试仍失败，请保存页面内容后刷新。</span>
</template>
```

- `preload()` 只准备代码和样式，可以在用户主动聚焦或指针停留时调用。建议在省流量模式下跳过。加载面板本身不发送问题。
- `open()` 返回 `Promise<boolean>`。连续点击共享同一次打开操作。加载中关闭、身份变化或加载失败时返回 `false`。退出登录时销毁旧实例，或传入含响应式 `scopeKey` 的配置并在切换账号时同步更新。
- `openDraft(text)` 打开面板，把一句话放进空闲的输入框。成功放入返回 `true`，已有草稿等情况下返回 `false`。它不会代发问题或读取页面正文。
- `openKnowledgeDraft(text, source)` 打开知识库并预填指定资料的问题，等待用户核对和发送。`source` 取自当前登录人所选集合的资料列表。见[可直接使用的 Vue 按钮](docs/guide/quick-start.md#只问这份资料)。
- 需要给出具体提示时，可用 `createAssistantLauncher()` 返回的 `openDraftWithStatus(text, signal?)` 或 `openKnowledgeDraftWithStatus(text, source, signal?)`。两者都返回 `Promise<DraftStatus>`。只有 `ready` 表示草稿已放入，仍需用户点发送。`busy` 时保留手头的编辑，`invalid` 时检查问题和资料，`cancelled` 表示已取消，`unavailable` 时提示用户重试。若仍打不开，请先保存页面内容再手动刷新。
- 用户取消或改选资料时，调用对应 `AbortController` 的 `abort()`。它只取消这次待打开的请求，已放入的草稿会保留。请勿自动重试、刷新或代发。
- `close()` 收起已打开的面板或取消待打开的操作。正在下载的静态资源可能继续传输，返回后不会自动挂载。要释放实例，请调用 `destroy()`。已销毁的实例不会重新打开。
- 在 Vitest 的 jsdom 里使用时，让 Vite 转换 SDK 样式。见 [Playground 配置](ai-assistant-vue-playground/vitest.config.ts)。[完整示例](ai-assistant-vue-playground/src/AssistantEntry.vue)还包括键盘、取消、重试和用户确认后刷新。

首次打开时推迟加载 Markdown 与代码高亮。格式化组件尚未到达或失败时，仍可阅读已转义的文字。消息中的远程图片默认显示为带目标域名的链接，用户自己上传的图片预览保持原有行为。

#### 打开前会下载多少内容

[启动与恢复检查](e2e/launcher/README.md)用同一个本地 Vue 页面分别测试直接加载、手写动态导入和公开启动器。每种方式预热一次，再在新的桌面 Chromium 上下文中各测 20 轮。表中只计打开前实际请求的 JS 和 CSS，按 gzip 压缩后的字节数扣除同组空白页面。

| 宿主加载 Vue 的方式 | 直接加载 | 手写动态导入 | 启动器 |
| --- | ---: | ---: | ---: |
| Vite 默认打包 | 191,260 | 8,173 | 8,769 |
| 通过本机 import map 共享 Vue | 183,497 | 830 | 1,436 |

普通打包下，启动器的首屏新增传输量约为直接加载的 1/22。完全共享 Vue 运行时时约为 1/128。手写动态导入体积更小，启动器额外处理重复点击、取消、身份变化和资源释放。打开后仍需加载界面，这两项比例不代表整页或回复提速。

| 普通打包 · 从点击到可输入 | P50 | P95 |
| --- | ---: | ---: |
| 直接加载 | 26.8 ms | 32.6 ms |
| 启动器首次点击 | 55.0 ms | 67.3 ms |
| 启动器已预加载 | 42.5 ms | 50.1 ms |

本轮复测使用本机回环服务，未模拟带宽限制。毫秒数会受机器负载影响。高频使用的页面可直接加载。偶尔使用的页面可在聚焦时提前准备。加载失败时提供重试，重复失败时提醒用户保存输入，仅在用户明确选择后刷新。

本次严格类型检查同时覆盖 UI、独立消费端、Playground 的应用与工具配置。README 组件原样放入无上层依赖的最小项目，分别连接 Starter 示例和独立服务。每次仅发送一次模型发现请求和一次流式首问。使用本地模拟回复验证链路，未衡量真实供应商回答质量。

### 在独立项目使用打包后的组件

仓库内的 Playground 默认依赖本地包。复制到其他项目时，把 `package.json` 中的 `@ai-assistant/vue` 依赖换成当前源码生成的 `.tgz` 路径，再运行 `npm install`。示例页只使用公开入口，无需复制 SDK 的源文件。主题选择器和命令面板使用独立的样式文件，首次打开助手时才加载聊天组件。

```ts
import { ColorThemeSwitcher, CommandPalette, useCommandPalette } from '@ai-assistant/vue/controls'
import '@ai-assistant/vue/controls.css'
```

在仓库的 `ai-assistant-ui` 目录可以一并验证独立安装、类型、示例测试和生产构建。

```bash
npm run build:publish
npm run smoke:package -- --check-playground
```

这两条命令只构建和验证本地包，不发布到 npm。独立 Playground 严格类型检查从 4 个错误降至 0 个，8 项测试及构建通过。浏览器验收使用本地 Demo，覆盖主题切换、Ctrl+K、首问和可编辑的追问。未测试真实模型响应质量。

## Starter 集成

环境要求：JDK 21、Maven 3.9+、Node.js 22。仓库内的 `ai-assistant-demo` 是可运行宿主示例，默认同样使用 Demo Provider。一键脚本会从 lockfile 安装前端依赖、构建真实 Web Component、打包并启动宿主：

```powershell
# Windows
.\scripts\demo-starter.ps1
```

```bash
# Linux / macOS
bash scripts/demo-starter.sh
```

手动等价命令：

```bash
npm --prefix ai-assistant-ui ci
npm --prefix ai-assistant-ui run build:publish
java scripts/InstallSpringLts.java
mvn -pl ai-assistant-demo -am -DskipTests package
java -jar ai-assistant-demo/target/ai-assistant-demo-1.0.1.jar
```

打开 `http://localhost:8080/`，或运行 Demo 的真实 HTTP 集成测试：

```bash
mvn -pl ai-assistant-demo -am test
```

在 Spring Boot 3 Servlet 宿主中接入时，显式添加 `spring-boot-starter-web` 和提供 `WebClient` 的 `spring-boot-starter-webflux`（或等效依赖）；Starter 不会自动带入它们。先确认组织仓库包含需要的版本，或在当前源码执行 `mvn -B -pl ai-assistant-server -am -DskipTests install` 安装到本机 Maven 仓库；依赖坐标不表示该包已经发布到 Maven Central。

```xml
<dependency>
  <groupId>com.aiassistant</groupId>
  <artifactId>ai-assistant-spring-boot-starter</artifactId>
  <version>1.0.1</version>
</dependency>
```

本项目在 Boot 3.5.16 上使用社区回移补丁的 Spring Framework `6.2.19-ltslab.1`。首次手动构建前运行 `java scripts/InstallSpringLts.java`，需要 JDK 21、Maven 和 curl。脚本校验公开发行包的 SHA-256，并将 Framework 模块安装到本地 Maven 仓库。离线安装可依次传入仓库目录和已下载的 ZIP 路径。Docker 和一键脚本会自动准备依赖。使用 Boot 父 POM 的宿主也要设置 `<spring-framework.version>6.2.19-ltslab.1</spring-framework.version>`。自行导入 BOM 的宿主应在 Boot BOM 前导入同版本的 `org.springframework:spring-framework-bom`。[补丁及签名](https://github.com/ltslab/lts-for-spring/releases/tag/3.5.16-ltslab.2)

零密钥开发配置：

```yaml
ai-assistant:
  provider: demo
  context-path: /ai-assistant
```

使用界面模型：在小助手设置的「更多操作 → 模型配置」中填写供应商、Base URL、API Key 和模型，保存并应用后立即使用。Starter 无需配置服务端模型，也无需启用额外开关；配置了助手后端地址时，聊天与文件处理默认经该后端转发。

服务端统一模型配置（可选）：

```yaml
ai-assistant:
  provider: openai
  base-url: ${AI_ASSISTANT_BASE_URL:https://api.openai.com/v1}
  api-key: ${AI_ASSISTANT_API_KEY}
  model: ${AI_ASSISTANT_MODEL:gpt-4o-mini}
  access-token: ${AI_ASSISTANT_ACCESS_TOKEN}
  allowed-origins: ${AI_ASSISTANT_ALLOWED_ORIGINS}
```

真实 Provider 不可达、鉴权失败或返回限流时，SDK 会返回可诊断错误，不会回退为 Demo 成功响应。供应商配置和默认模型见[配置说明](docs/guide/configuration.md)。

### 启用私有知识库 HTTP 接口

在集成了登录身份的 Spring Boot 3 宿主中显式开启。使用只有服务账号可访问的持久化目录。该功能默认关闭，与 `rag-enabled` 分开配置。

```yaml
ai-assistant:
  knowledge:
    enabled: true
    directory: ${ASSISTANT_PRIVATE_KB_DIR}
    business-timezone: Asia/Hong_Kong
```

每次请求都要能取得已认证的 Servlet `Principal`。普通 Principal 仅适用于单租户。多租户宿主可实现 `KnowledgeIdentityResolver.TenantPrincipal` 或提供自己的 `KnowledgeIdentityResolver` Bean，从已验证的会话或令牌提取租户和用户。登录租户与已验证的签名租户不一致时默认返回 403。共享访问令牌、`X-User-Id` 或未签名的 `X-Tenant-Id` 均不能代替身份。

独立服务可设置 `AI_ASSISTANT_KNOWLEDGE_ENABLED`、`AI_ASSISTANT_KNOWLEDGE_DIRECTORY` 和 `AI_ASSISTANT_KNOWLEDGE_BUSINESS_TIMEZONE`。直接启动且没有接入用户认证时，开启后会返回 401。宿主应在上传、替换、删除与取消前明确取得用户确认，按自身认证方式处理授权与 CSRF。

在已登录的同源页面上可用以下代码查询已上传的资料。若宿主要求额外令牌，请通过其认证请求封装发送。

```js
const response = await fetch('/ai-assistant/knowledge/search', {
  method: 'POST',
  credentials: 'same-origin',
  headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ collection: 'travel', query: '上海住宿标准', asOf: '2025-07-01' }),
})
if (!response.ok) throw new Error(`检索失败 HTTP ${response.status}`)
const { evidence } = await response.json()
```

以下路径相对 `/ai-assistant/knowledge`。完整字段见 [OpenAPI](docs/api/openapi.json)。

| 目的 | 请求与结果 |
| --- | --- |
| 确认能力、查看资料 | `GET /capabilities`、`GET /documents?collection=travel` |
| 上传或替换 | `POST /documents` 提交 multipart 的 `file`、`collection` 和可选 `replaceId`，可附制度生效日期 |
| 检索原文 | `POST /search` 支持显式 `asOf`，不从检索词推算日期。没有命中时返回空列表 |
| 按集合或指定版本提问 | `POST /answer` 查询集合。`POST /documents/{id}/versions/{version}/answer` 只查指定版本，找不到依据时不会改查其他文件 |
| 删除 | `DELETE /documents/{id}?collection=travel` 成功返回 204 |
| 排队入库 | `POST /ingestions` 支持同样的上传字段及 `Idempotency-Key`。202 仅表示受理 |
| 查看或取消任务 | `GET /ingestions`、`GET /ingestions/{id}`、`DELETE /ingestions/{id}`。以返回的任务状态为准，取消不会删除已入库的文档 |

本地实际 HTTP 验证覆盖上传、替换、检索、删除、跨用户隔离、异步重试与撤销登录。独立服务的四个探测入口默认返回 404，开启但无登录身份时返回 401，两种情况下普通 Demo 聊天均可恢复。Starter 与支持模块共 1,664 项通过，4 项 Redis 跨副本测试因无 Docker 跳过。此处记录文档检索阶段的结果。

### 用证据回答制度问题

在已登录的宿主中上传一份制度，设置适用日期后，用 `POST /knowledge/answer` 或以下代码提问。接口路径相对 `/ai-assistant`。普通聊天不会自动切换成知识问答。

```ts
import { answerKnowledge } from '@ai-assistant/vue/core'

const result = await answerKnowledge('/ai-assistant', {
  collection: 'travel',
  question: '截至2025-07-01，2人同行的住宿标准',
})
console.log(result.groundingStatus, result.answer)
for (const item of result.evidence) {
  console.log(item.sourceName, item.version, item.charStart, item.charEnd)
}
```

- “昨天到今天的住宿标准”会先要求确定单日。即使同时传入旧的 `asOf`，也不会静默沿用。收到 `date_clarification` 后，可将返回的 `refinement.query` 显示为可编辑草稿。请让用户核对主题、人数等条件，再将确认的单日作为 `asOf` 与草稿一起提交。旧服务没有该字段时需手动删掉冲突的日期。每次调用独立处理。
- 没有可用资料、适用版本冲突或员工类别不明确时，返回 `modelCalled=false` 和空证据。默认回答状态 `evidence_provided_unverified` 表示模型看到了资料，引用和结论仍需核对。
- 设置 `ai-assistant.knowledge.grounding.enabled=true` 可开启逐条引文核对和第二次模型复核，可能增加耗时和模型用量。`claims_model_checked` 的 `claims[].citations[]` 提供来源编号和原文绝对 UTF-16 区间，结束位置不包含在内。模型复核仍可能出错。`insufficient_support` 不展示未通过复核的草稿。
- 私有资料默认使用宿主配置的模型。客户端传入上游地址等模型连接头会被拒绝。仅当宿主允许资料发送到客户端选择的地址时才开启 `ai-assistant.knowledge.allow-client-upstream`。独立服务对应 `AI_ASSISTANT_KNOWLEDGE_ALLOW_CLIENT_UPSTREAM`。内网访问仍受单独限制。

本阶段用同一源码构建 Java 与 Vue 包，本地 Maven 通过 2,256 项，4 项 Redis 跨副本测试因无 Docker 跳过。Vue 通过 717 项测试，真实安装包通过严格类型检查和带登录身份的本地 HTTP 测试。使用合成资料及模拟模型，未验证真实模型准确率，未发布依赖。

### 在悬浮助手里核对资料和修改条件

在已经集成宿主登录、开启知识库的项目中，给 Vue 插件增加 `knowledge` 配置。以下示例使用同源的 `/ai-assistant` 和 `travel` 集合。默认隐藏入口。

```ts
import { reactive } from 'vue'
import AiAssistant from '@ai-assistant/vue/core'
import '@ai-assistant/vue/dist/style.css'

const knowledge = reactive({ collection: 'travel', label: '差旅制度', scopeKey: 'session-1' })
app.use(AiAssistant, { baseUrl: '/ai-assistant', locale: 'zh', autoMountToBody: true, knowledge })
```

1. 点击标题旁的“知识库”，输入“截至2025-07-01，2人同行的上海住宿标准”。知识问答只用宿主指定的后端和令牌，不读取普通聊天的模型连接设置或历史。
2. 展开来源查看版本、页码或工作表以及原文片段。只有结构化引文能在该版本原文中精确定位时才会高亮。未复核的模型回答不会凭文字中的编号生成高亮。
3. “修改条件”会把问题和固定日期放回输入栏。“继续追问”会预填问题并换行。核对文字后再发送，模型不会收到整段对话。日期范围待澄清时需要选定单日。停止后可重试。

![合成差旅制度示例中，用户在知识库面板内展开原文核对引文](docs/assets/knowledge-chat.png)

知识问答仅在当前面板内保留最近 8 轮，返回聊天、关闭、新建或页面离开时清空。它不进入普通聊天的持久化历史。切换账号或退出登录时请同步更换响应式 `knowledge.scopeKey`，或卸载后再挂载组件。该标识仅用于清除本地界面，不发给服务器，不得填入密钥。访问控制仍由后端逐次验证。

若模型引用了本轮未提供的来源，或引文在指定原文中无法连续匹配，知识问答返回 HTTP 502 和 `KNOWLEDGE_CITATION_MISMATCH`。组件会提示引文核对失败，可手动重试。普通网关错误仍显示通用提示。即使引文位置正确，仍应核对原文中的日期、适用条件和金额单位。

#### 只问这份资料

两份月报里都有“净收入”，只想看其中一份时，点“提问范围”旁的“全部资料”，按文件名搜索，选中后核对版本再发送。也可以展开已有回答下方的来源，点“只问这份”。切换文件保留草稿，点“恢复全部资料”可回到当前集合。

资料被替换或不可用时，面板会保留问题并暂停发送。请重新选择、核对版本，再点发送。身份或权限校验返回 401 或 403 时，面板会清空本次问答、草稿与选择。自建界面请参照[指定资料问答的 TypeScript、Java 和 HTTP 示例](docs/api/reference.md#指定资料问答)。

模型明确报告回答或引用复核因长度限制中断时，面板会保留问题、适用日期和所选版本，隐藏未完成的回答。你可以把“住宿和餐费分别怎么报销？”拆成两个问题，或点“重试”。系统不会自动再次发送。

如果这时点了历史问题的“修改条件”，先选择“保留草稿”或“替换草稿”。保留后仍能重试刚才的问题，替换后可以修改旧问题，点发送才会提交。

#### 核对报表里的金额

提问时可以写“按月报原单位，列出本期和上期净收入”。如果表头标了“单位：万元”，表内的 `356` 应写成“356 万元”。助手检测到回答把它写成“356 元”时，会隐藏这次回答并保留来源。点文件名展开原文，核对表头和年份，再点“修改条件”补充要查的行或列。修改不会自动发送。

询问季度金额时，请同时说明年份和季度。询问股数时，助手会提醒模型按股数列保留单位和表示减少的括号。金额检查只覆盖能识别单位和数值的表格片段。列错位、单位跨页、单价例外等情况仍需对照原文。详见[金额单位检查的范围](docs/api/reference.md#表格金额的单位检查)。

**读有多个日期的表格**　可以问“2025 年末设备余额合计是多少？”或“截至 2025-12-31，债券的公允价值是多少？”。期末余额是当天的金额，本期净变动是这段时间的增减。要查增减，请在问题里明确写出“净变动”。只想了解费用构成，可以问“主要有哪些费用？”。

如果中间一列写的是“调整额”，可以问“表中2025年8月31日列和4月30日列的应收款分别是多少？”两端的数值才是各自日期的金额。例如，应收款一行依次为 50、12、62 万元，答案应是 8 月 31 日 62 万元、4 月 30 日 50 万元。若想查询某项制度在一段时间里是否适用，请先选定一个具体日期。

当同一版本的原表能定位到对应单元格时，助手会核对回复中的金额和引文。表头和金额分在两个片段时，请同时核对两个来源。若金额或引用对不上，生成的结果会被隐藏。展开原表后点“修改条件”，补充日期、行名或要查的口径，再手动发送。

#### 从一句回答跳到原文

开启逐条引文复核后，点结论后的编号即可展开对应版本的原文。两条结论都引用同一份文件时，各自的编号只定位与这条结论相关的段落。键盘用户可以聚焦编号后按 Enter，核对完按 Esc 或点“返回回答”回到原处。

![合成差旅制度中的两条结论标有各自的来源，点击编号可核对原句](docs/assets/knowledge-citations.png)

同一结论在同份资料中引用多处时，点上下按钮或用方向键逐处查看。工具栏显示文件名、版本和可用的页码或表格行号。核对原文直接使用当前回答已返回的证据，不会再次请求文档。仍可手动展开下方的文件查看上下文。

只有 `claims_model_checked` 且结构化结论、来源顺序和原文位置能与回答核对时，编号才提供跳转。未复核的回答、格式不同的旧服务、模型自行写出的编号均保留为文本。引文匹配和模型复核仍可能遗漏条件，请以适用版本的原文为准。

#### 只改人数或适用日

在知识库面板先问“2人同行的上海住宿标准”，并选定日期。收到有资料依据的答复后，可以直接输入“那 3 人呢？”或“换成2025年7月3日”。面板会显示完整问题和日期，突出改动的位置。

![短追问的核对卡显示完整问题与日期，用户可选择保留原文或使用草稿](docs/assets/knowledge-followup.png)

- 选择“使用草稿”会把条件放进输入栏。检查后再发送。选择“保留原文”或按 Esc 可放弃建议。出现建议时，回车只会将焦点移到“使用草稿”。
- 草稿有一个明确人数时，可点人数按钮直接修改。支持 1 到 9999 的整数，方向键可加减，回车应用，Esc 取消。仍在澄清日期时，调整人数不会绕过日期确认。
- 建议只用当前知识库中最近一次成功答复的 `refinement.query` 和适用日，用户可以清空日期。发送时不会附上上轮答复、原文或整段聊天。新话题请直接输入完整问题。

当前源码构建支持部分中文短追问和完整日期。遇到多组人数、数量区间或旧服务缺少必要信息时，请直接编辑完整问题。

#### 接着问餐补，或换一类员工

在知识库面板先问“试用期员工去苏州出差，3人同行2晚，住宿标准 FIELD-417”，选择 2025-09-17。收到有依据的答复后，逐次核对并发送以下追问。

| 追问 | 发送前可以核对的变化 |
| --- | --- |
| 那餐补呢？ | 将住宿改为餐补，保留试用期员工、苏州、人数、晚数、编号和适用日 |
| 换成正式员工呢？ | 只改适用人群，继续查询餐补 |
| 按今年的新制度 | 清除沿用的固定日，由服务按业务时区选择今年生效且当前适用的版本 |

支持把两个明确的修改放在一起，例如“换成正式员工，14位同行”或“改成4人，按2024-02-29”。面板只突出实际变化，点击“使用草稿”后仍需再次发送。建议来自最近一轮可用的查询条件，不会把上轮金额或证据拼进问题。如果修改目标不唯一、日期选择冲突或已限定生效年，请编辑完整问题。

对于能明确识别出单一差旅费用的中文问题，回答检索会在截取候选和重排之前核对费用项目。关键词和混合检索都会保留编号、日期及人群限制。餐补与餐费、交通补贴与交通费分别处理。若只有相同出差编号的住宿条款，餐补问题将返回 `no_evidence`。普通文档搜索仍保留原来的排序。

启用主张复核后，纯知识问答会在原文坐标上核对明确写成阿拉伯数字加“元”或“万元”的金额。多种费用写在同一段时，只有能明确对应到所问项目的分句可以支持该金额。复核未通过会返回 `insufficient_support`。这些检查不自动换算总额、单位、币种或判定全部报销条件。多费用比较、其他领域和无法识别的问法仍需核对原文。

这次在本地通过 1,222 项 Vue 测试、53 项 Chromium 测试、8 项 Playground 测试和严格 TypeScript 检查。Java 全模块通过 2,697 项，缺少 Docker，4 项 Redis 跨副本检查跳过。安装后的 Vue 包完成 14 次知识库 HTTP 提交。独立目录重建的 npm 包 SHA-256 与验收包一致，未在包管理平台发布。

[差旅检索回归](e2e/knowledge-travel/README.md)使用相同的 48 道合成题和 11 段资料，分别核对返回 1 条和 6 条的结果。词法和等值向量混合两条路径共检查 192 次，另做 192 次知识库身份隔离检查。337e543 的一次本地对照中，115 次来源不符，40 次在无适用依据时命中。本阶段两项均为 0，误拒和知识库越界均为 0。夹带无关费用也计为来源不符。上述结果只覆盖该合成集，未衡量真实模型回答质量。多人共用凭据的部署应由宿主按已验证账号隔离会话。

### 在 Java 宿主内存储和检索私有资料

本地构建的 Starter 提供同步 `KnowledgeService`。下面的 Java 21 示例在新建的临时目录里写入一份合成制度，按指定日期查询原文，验证另一个用户看不到该资料，最后删除这份示例文档。使用默认词法检索，无需模型密钥。

```java
import com.aiassistant.knowledge.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;

public class SearchPolicies {
    public static void main(String[] args) throws Exception {
        var config = new KnowledgeProperties();
        config.setDirectory(Files.createTempDirectory("policy-example-").toString());
        var store = new FileKnowledgeStore(config, new ObjectMapper());
        var knowledge = new KnowledgeService(config, store);
        var owner = new KnowledgeModels.Scope("example", "reader-a");
        var other = new KnowledgeModels.Scope("example", "reader-b");
        var policy = new KnowledgePolicy("travel", "2025-07-01", "2026-01-01");
        var doc = knowledge.ingest(owner, "travel", "上海差旅.md",
                "上海住宿标准：每人每晚 500 元。", null, policy);
        var day = "2025-08-01";
        try {
            var hits = knowledge.search(owner, "travel", "上海住宿标准", 5, "lexical", day);
            if (!knowledge.search(other, "travel", "上海住宿标准", 5, "lexical", day)
                    .evidence().isEmpty()) throw new IllegalStateException("用户范围错误");
            knowledge.validateEvidence(owner, "travel", hits.evidence(), day);
            var source = hits.evidence().getFirst();
            System.out.println(source.sourceName() + " v" + source.version() + " " + source.text());
        } finally {
            knowledge.delete(owner, "travel", doc.id());
        }
    }
}
```

集成时使用受控存储目录，按已验证的租户和用户身份构造 `Scope`。示例中的固定身份仅用于演示，不要信任前端传来的用户或租户字段。集合是同一身份下的分组，未提供集合时使用 `default`。每次查询、展开上下文、验证引用和删除都要使用正确的身份与集合。文件存储只适用于单节点，目录需由服务专用，不能在多实例之间共享。

传 `replaceId` 可替换同一集合中的资料；内容改变后旧版证据不可复用。展示或送交模型前，用相同的业务日复验来源，校验不通过时丢弃旧结果并重新检索。超出有效期或没有证据时，不应给出确定的制度结论。需要按人群或生效年份筛选时，在 `searchApplicable` 和 `validateApplicableEvidence` 中传递同一 `KnowledgeApplicability`。

`search` 返回匹配片段，单独命中编号不保证包含所需条文。可使用 `expandContext` 获取授权范围内的相邻片段。上传文件时调用 `upload` 保留结构化位置，核对返回的 `limitations`。本阶段提供 Java 宿主 API，HTTP 入口须按上文显式启用。

如果问的是短手册编号，可将示例中的检索和复核改为下面的写法。只有在编号唯一、结构受支持、来源额度与字符预算都允许时，才会补充整份短手册。补充段落的分数是 0，不能当成新的排序命中。任一原始来源过期、被替换或被删除，都应重新查询。

```java
var rule = new KnowledgeApplicability(day, null);
var selection = knowledge.searchWithContext(owner, "travel", "TRIP-204？", 5, rule);
selection.validation().run();
for (var item : selection.evidence()) {
    System.out.println(item.sourceName() + " v" + item.version() + " " + item.text());
}
```

要复现编号示例，可将上面的入库文本替换为 `"# 差旅短手册\n\n文档编号：TRIP-204\n\n## 适用范围\n上海市内出差\n\n## 报销标准\n住宿每晚500元。"`。读取证据只需使用可信身份，写入、替换和删除均须由宿主授权，示例中的操作仅限新建的临时目录。

#### 给问题和文档使用不同的编码提示

同一句话在不同资料里的叫法会变。已有向量模型的宿主可以同时利用关键词和意思相近的资料。下面以 [multilingual-e5-small](https://huggingface.co/intfloat/multilingual-e5-small) 的输入约定为例。已注册 `EmbeddingProvider` 并返回相应的向量时，可在自己的 Spring Boot 配置加入以下内容。

```yaml
ai-assistant:
  knowledge:
    enabled: true
    retrieval-mode: hybrid
    answer-fusion: relative-score
    embedding:
      query-prefix: "query: "
      document-prefix: "passage: "
```

保留每个冒号后的空格。组件只给向量模型的输入加前缀。问题、证据原文、高亮位置和文档版本均保持原样。只给需要区分问题和文档的模型配置前缀。已经在提供器中加过前缀时，保留默认空值即可。

- 只调整问题前缀可复用已存文档向量。调整正文前缀后会按新输入重新生成向量。更换模型、权重或向量算法时请同步更新提供器的 `Model.revision`。批次字符上限包含每个输入的前缀。
- `relative-score` 分别比较两组候选内部的分差，再结合原有名次。任一组缺失、只剩一条或得分几乎相同时，沿用原有按名次合并的方法。分数只适合在本次检索内排序，不能当成答案的正确概率。
- 新排序只用于混合检索的回答候选。显式搜索接口保持原有名次算法。服务端仍先核对账户、资料范围、适用日期和完整编号，并在使用候选前重验来源。需要恢复原排序时将 `answer-fusion` 设为默认的 `rank`。
- 配置本身不会下载或启动模型。未接向量提供器时请保留默认 `retrieval-mode: auto`，此时只用关键词。私有资料只应交给宿主授权的提供器。

本轮公开开发题来自[香港 1823](https://data.gov.hk/tc-data/dataset/hk-dpo-statistic-qa202502/resource/d408c198-ae66-47dc-b24f-12529c6f21e4)、[臺北市政府資訊局](https://data.taipei/dataset/detail?id=203f1657-bb4a-45a7-b25f-279b63136645)和 [TAT-QA](https://github.com/NExTplusplus/TAT-QA)。用同一份本地服务包分 24 组检索，每组最多 240 份资料。中文资料只放答复正文，财报资料使用表格和正文。每次请求 20 个片段，按正确文档第一次出现的位置计分。

| 找到正确文档的题数 | 只用关键词 | 混合检索按名次合并 | 混合检索加相对分差 |
| --- | ---: | ---: | ---: |
| 中文问答 5,330 道，第一条命中 | 3,230 | 3,469 | 3,565 |
| 财报题 986 道，第一条命中 | 619 | 609 | 630 |
| 合计 6,316 道，前五条命中 | 5,393 | 5,572 | 5,582 |
| 合计 6,316 道，前二十条命中 | 5,972 | 6,060 | 6,091 |

同样使用预先计算的本地 E5 向量时，新排序让 303 道题的第一条从错变对，也让 186 道从对变错。每种查法另做 12,632 次跨账户、跨单位检查，均未取到原范围资料。检索命中只衡量出处，不能代替回答准确率、真实模型延迟或企业业务验收。接入前建议用自己的模型和资料对比两种排序。

#### 按一个完整编号提问

用户可以直接问“TRIP-204 的住宿标准是多少？”或“产品编号 KITE-XR-204-A 的保修期是多久？”。知识问答会先找出完整编号，再在这些片段里比较其余关键词。只有相邻型号或无权读取的资料时，返回 `no_evidence`，不请回答模型猜测。查询 `KITE-XR-204` 不会因为分块截断而误认 `KITE-XR-204-XL`。

- 适用于 `POST /knowledge/answer`、Java 的 `answer` 与 `searchWithContext`。支持由字母和数字组成、用连字符或下划线分隔的单一业务编号。不会把日期、文件路径、多编号对比或明确排除的编号作为整本手册的选择依据。
- 短手册必须有明确且唯一的编号声明，仍受文档版本、适用日、授权、结构、来源数量和字符预算限制。旧文档缺少完整原文、编号恰在片段边缘且无法确认边界时，可能需要重新入库。
- 普通 `search` 仍按相关性检索。若只要直接命中的片段，用 `search`。若要核对带编号的完整规则，使用问答或 `searchWithContext`，并检查 `limitations`。

本地源码构建通过 42 项编号专项测试。用 64 篇合成文档、38 个编号场景各派生 4 个问法，检查问答所用的前 6 个来源。与上一版 `d7e0d1b` 相比，包含目标文档标注事实的问法从 42/96 增至 96/96，缺失编号时返回空证据从 14/56 增至 56/56，混入其他文档从 111/152 降至 0/152。

单独复核原有 72 道合成题，来源上限为 5、6、20 时结果一致。直接检索包含完整标注事实的仍为 42/58，补入上下文后仍为 58/58，两种方式的 14 道无资料问题均返回空。重复问法和不同上限不计为独立业务样本。以上结果只衡量来源覆盖，未验证生产召回率或真实模型的回答准确率。4 项 Redis 跨副本测试因无 Docker 跳过，尚未发布新包。

### 隔离模型请求和宿主工具

用当前源码构建 Starter 后，普通聊天仍可使用宿主注册的工具。工具描述和参数按请求生成独立快照，宿主可按当前权限生成元数据。请勿依赖两次 `toOpenAiToolsArray()` 返回同一对象。工具抛出异常时，内置阻塞和流式调用只把通用失败提示交给模型，避免把异常中的业务记录或凭据带入下一轮。工具成功返回的内容仍会进入对话，宿主应限制返回字段，并在写入前单独核验授权和用户确认。

使用 Java 执行器构造 `knowledge_answer` 请求时，SDK 跳过工具元数据，复查证据有效性和执行时限。使用 `KnowledgeModelAttemptScope.open(selection.validation())` 包住带有已授权证据的同步请求，在退出时关闭该作用域。撤销或超时后停止后续尝试。已经发出的请求无法撤回，取消也不能证明远端计算已停止。HTTP 问答通过上述专用接口进入。

本地 Maven 验证通过 1,961 项，另有 4 项 Redis 跨副本测试因缺少 Docker 跳过。验证使用合成数据、本地模拟模型和实际打包的 Vue 客户端，覆盖请求隔离、工具异常、取消、重试和知识库 HTTP 生命周期。未验证真实模型准确率，未发布新版依赖。

### 让排队时间计入一次任务的时限

Java 21 宿主可以复用一个 `TaskExecutionRunner`，限制并行任务和排队数量。在调用线程上捕获身份，工作线程只使用显式绑定的上下文。执行器默认关闭，下面的示例主动开启。实际接入时按应用生命周期创建和关闭执行器，不要为每次请求创建一个线程池。

```java
import com.aiassistant.config.TaskExecutionProperties;
import com.aiassistant.execution.TaskExecutionRunner;
import com.aiassistant.service.llm.StreamRequestContext;
import java.time.Duration;

public class BoundedRead {
    public static void main(String[] args) {
        var settings = new TaskExecutionProperties();
        settings.setEnabled(true);
        settings.setWorkers(2);
        settings.setQueueCapacity(4);
        settings.setTimeout(Duration.ofSeconds(5));
        try (var runner = new TaskExecutionRunner(settings)) {
            var request = StreamRequestContext.capture();
            String result = runner.execute(() -> {
                try (var ignored = request.attach()) {
                    return "已完成";
                }
            });
            System.out.println(result);
        }
    }
}
```

队列满时会抛出 `RejectedExecutionException`。希望主动停止时，可在提交前创建 `TaskExecutionControl` 并传给 `execute(control, operation)`。超时或取消会阻止迟到结果返回。已开始的阻塞调用可能继续占用工作线程，宿主仍要配置 I/O 超时和取消动作。显式绑定请求时，请遵守 Servlet 生命周期。知识库入库、任务、计时和清理线程不再继承创建线程的隐式请求状态。此阶段提供宿主侧执行器，现有 HTTP 接口不会自动套用示例的五秒限制。

本地测试先复现了入库线程、任务线程和清理线程意外继承请求状态的三个反例。修复后 Starter 共 1,736 项通过，4 项 Redis 跨副本测试因缺少 Docker 跳过。上面的示例已使用构建出的 JAR 编译运行。结果仅对应当前源码，宿主仍需单独验证自己的拦截器与取消逻辑。

### 异步操作的身份、进度与取消

在宿主已经认证的请求线程上捕获用户上下文，并在每个工作线程上单独绑定。下面的 Java 21 示例将一个已授权的读取操作放到宿主的线程池。调用方可以在提交前创建 `TaskExecutionControl.start(Duration.ofSeconds(5))`，把同一对象传给 `submit`，在用户停止时调用 `control.cancel()`。

```java
import com.aiassistant.execution.TaskExecutionControl;
import com.aiassistant.observability.ExecutionProgress;
import com.aiassistant.service.llm.StreamRequestContext;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Supplier;

public class ScopedRead {
    public static Future<String> submit(ExecutorService pool, TaskExecutionControl control,
                                        Supplier<String> read, Runnable cancelRead) {
        var request = StreamRequestContext.capture();
        return pool.submit(() -> {
            try (var context = request.attach(); var task = control.install()) {
                String result;
                try (var cancellation = control.register(cancelRead);
                     var phase = ExecutionProgress.phase(ExecutionProgress.Stage.RETRIEVAL)) {
                    control.check();
                    result = read.get();
                }
                return control.finish(() -> result);
            }
        });
    }
}
```

在捕获之前用 `ExecutionProgress.attach(observer)` 注册观察者，并用 try-with-resources 在原线程逆序关闭。阶段结束包含取消和失败，不能视为业务成功。绑定期间保留请求的 Principal、租户及日志上下文，任务 ID 只用于关联，不能当成权限凭据。宿主须在读取时复核实际授权，并在 Servlet 请求生命周期内完成需要访问该请求的操作。

每个任务使用单独的控制对象。超时在检查或提交结果时生效，阻塞中的外部调用需自行设置超时并提供可安全取消的 `cancelRead`。本阶段只提供宿主可调用的 Java API，不会自动为已有端点增加任务调度或取消。

本地在独立 Java 21 消费者中复用了同一个工作线程。第一次读取被取消，迟到结果被拒绝，下一次读取成功，原观察者没有收到下一次任务的事件。Starter 本地验证 1,049 项通过，4 项 Redis 跨副本测试因无 Docker 跳过。这些结果来自源码构建，已发布包需另行核对。

### 给文档片段保留可核对的来源位置

使用当前源码构建的 Starter 时，可以在宿主接收 `MultipartFile` 后调用 `extractDocument`。它返回规范化文本、来源块和解析限制。PDF 记录物理页码，Excel 记录原工作表和行列，Word 与普通文本不推测页码。原有 `extractText` 调用无需修改。

```java
import com.aiassistant.service.ExtractionLimits;
import com.aiassistant.service.FileParserService;
import com.aiassistant.service.ParsedDocument;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import org.springframework.web.multipart.MultipartFile;

public class SourceLocations {
    public static ParsedDocument read(MultipartFile file) throws IOException {
        return new FileParserService().extractDocument(file, ExtractionLimits.knowledge(100_000), () -> {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
        });
    }

    public static String excerpt(ParsedDocument doc, ParsedDocument.Block block) {
        return doc.normalizedText().substring(block.charStart(), block.charEnd());
    }
}
```

使用 `doc.blocks()` 选择片段，偏移按 Java 字符串的 UTF-16 单元计算，左闭右开。页码、行号、列号从 1 开始，工作表索引从 0 开始。读取前要确认调用方有权访问整份文件，读取后先检查 `doc.limitations()`。**隐藏的表、行和列也可能进入正文**，需要限制可见内容时请先导出已授权的副本。公式只读取保存的结果，不重新计算。

PDF 需要 PDFBox，Office 格式需要相应的 Apache POI 依赖。文本使用 UTF-8，未提供扫描件 OCR。超过限制时拒绝整份文档，调用方应处理 `ExtractionLimitException`。取消检查发生在解析步骤之间，无法中断全部第三方库内部工作。此阶段提供 Java 解析接口，尚不包含知识库上传或检索服务。

本地用 JDK 21 和构建出的 Starter 运行示例，核对了换行和含补充字符的中文片段。结构化解析测试 66/66 通过，覆盖 PDF 空白中间页、表格稀疏行列、隐藏列提示、公式缓存、资源上限和取消。Starter 总计 976 项通过，4 项 Redis 跨副本测试因无 Docker 跳过。结果来自源码构建，已发布包需另行核对。

### 在 Java 中判断制度适用日期

需要按单日选择制度时，可以直接调用当前源码构建的 Starter 包里的 `KnowledgeDateResolver`。知识问答接口使用同一解析器，检索接口只读取显式日期。示例中的固定时钟对应香港时间 2026 年 1 月 1 日凌晨。

将下面的代码保存为 `PolicyDates.java`，在引入该版本 Starter 的 JDK 21 项目中运行。两次提问都传入上轮已确认的日期 `2024-05-01`。

```java
import com.aiassistant.knowledge.KnowledgeDateResolver;
import com.aiassistant.knowledge.KnowledgePolicy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

public class PolicyDates {
    public static void main(String[] args) {
        var zone = ZoneId.of("Asia/Hong_Kong");
        var clock = Clock.fixed(Instant.parse("2025-12-31T16:30:00Z"), zone);
        var resolver = new KnowledgeDateResolver(clock, zone);
        var previous = resolver.resolve("年假标准", "2024-05-01", null);

        var range = resolver.resolve("昨天到今天的住宿标准", null, previous);
        if (range.needsClarification()) {
            System.out.println(range.clarification());
        }

        var single = resolver.resolve("截至2025-07-01，2人同行的住宿标准", null, previous);
        if (!single.needsClarification()) {
            var policy = new KnowledgePolicy("travel", "2025-07-01", "2026-01-01");
            System.out.println(single.asOf() + " " + single.query());
            System.out.println(single.applicability().applies(policy));
        }
    }
}
```

第一问要求用户指定具体日期，`range.asOf()` 为 `null`，此时应暂停检索。第二问输出 `2025-07-01 2人同行的住宿标准` 和 `true`，人数条件保留在 `query()` 中。制度自生效日当天起适用，失效日当天起不再适用。

接入时由宿主提供业务时区、时钟及同一用户会话中可继承的上轮结果。文本中的日期范围、矛盾日期或模糊年份需要澄清。第二个参数是结构化日期，只接受有效的 `YYYY-MM-DD` 或 `null`，格式错误会抛出 `IllegalArgumentException`。

#### 修改日期时保留业务条件

用户先查“截至2025-07-01，2人同行的上海住宿标准”，再问“上个月初到本月末，3位同行的上海住宿标准”。助手会清空旧日期并保留“3位同行的上海住宿标准”。用户选择一个适用日并再次发送后，助手才会检索对应的制度。宿主可用 `needsClarification()` 或 HTTP 响应中的 `groundingStatus === 'date_clarification'` 判断是否需要停下来询问。

| 输入片段 | 助手如何处理 |
| --- | --- |
| 本月1日到15日、上周到这周、今年5月到7月 | 等待用户确认单日，忽略过期的结构化日期和上轮日期 |
| 7月1–3日、七月一日至三日、2025/07/01 至 2025/07/03 | 从草稿中移除整段范围，保留城市、人数、晚数和问题主题 |
| 1000余位同事、2025张发票、2.5-3.5天 | 保留原数量和单位 |
| 每周一至周五的考勤规定、《上周到本周的住宿标准》 | 保留周期性规定或书名 |

这组改动需从当前源码构建。用相同的 376 项日期、制度和知识问答用例复跑，修改前 67 项失败，修改后全部通过。使用固定时钟、合成制度和模拟模型，未测真实供应商。中文时间表达按支持的语法识别，遇到缩写、专有名称或复杂条件，仍需核对澄清后的草稿。未发布新包。

## Java 与 Vue 的多轮 API

Java 客户端原有的 `chat` 和 `chatStream` 仍是独立请求。需要连续追问时，为每个用户和任务创建单独的 `ChatConversation`。历史只留在当前对象里，不依赖服务端会话，也不要让多个账号共享它。

```java
var client = com.aiassistant.client.AiAssistantClient.builder()
    .baseUrl("http://127.0.0.1:8080/ai-assistant").build();
try (var conversation = client.newConversation()) {
    System.out.println(conversation.chat("上海出差 2 人 3 晚，整理一份差旅清单。"));
    conversation.chatStream("那餐补呢？", System.out::print);
    System.out.println(conversation.history().size());
    conversation.clear();
}
```

每个会话一次接受一个请求。另一个线程可调用 `cancel()` 停止当前调用并保留已完成问答，调用方会收到 `CancellationException`。调用 `clear()` 可取消并清空，`close()` 还会关闭会话对象。使用 `client.newConversation(8000)` 可降低字符预算。独立请求使用原来的 `client.chat(...)`。普通回答逐段交付，显式查库在流正常结束后一次交付。权限错误、半截查库事件和超大查库响应不会先把部分结果交给回调。

Vue 自建界面可在组件 `setup()` 或 `<script setup>` 中选择记住问答。默认的 `useAiAssistant()` 保持单次调用。主入口与 `/core` 均支持以下方式。

```ts
import { useAiAssistant } from '@ai-assistant/vue/core'

const assistant = useAiAssistant({ rememberChat: true })
async function askAboutTravel() {
  await assistant.chat('上海出差 2 人 3 晚，整理一份差旅清单。')
  if (assistant.error.value) return
  await assistant.stream('那餐补呢？')
  if (assistant.error.value) return
  console.log(assistant.history.value.length)
  await assistant.chat('另一个问题', { separate: true })
}
```

将停止按钮绑定到 `assistant.cancel`，新建对话时调用 `assistant.clearConversation()`。切换身份、离开页面或卸载组件时，当前实例清空问答。示例中的对话用于演示请求链路，未接入真实资料时请勿将生成内容当成报销依据。

## Java 客户端的流式回答

使用 JDK 21 和本仓库构建的 `ai-assistant-client` 连接已启动的本机 Demo。把每次回调收到的内容按顺序拼接，保留段落开头、中间和末尾的换行。

```java
var client = com.aiassistant.client.AiAssistantClient.builder()
        .baseUrl("http://127.0.0.1:8080/ai-assistant")
        .build();
var answer = new StringBuilder();
client.chatStream("你好，请介绍一下这个系统。", answer::append);
System.out.print(answer);
```

在可抛出 `Exception` 的方法中运行。包含空 `data:` 的事件可能回调空字符串，只有心跳注释的事件不会回调。不要对分片调用 `trim()` 或自行添加换行。

本地运行 `mvn -f ai-assistant-client/pom.xml verify` 通过 34 项测试。确定性 Demo 下，Starter 示例和独立服务的流式拼接结果都与同一问题的同步回答逐字相同。该修复适用于当前源码构建，已发布的 Maven 包需另行核对。真实模型两次独立生成的文本可能不同。

## Vue 3 与 Web Component

Vue 3：按[同一提交的本地首问步骤](docs/guide/quick-start.md)构建 `.tgz`，再在宿主中安装实际打出的文件。不假设 `@ai-assistant/vue` 已发布到公共 npm。

```bash
npm install "<源码目录>/ai-assistant-ui/ai-assistant-vue-1.0.1.tgz"
```

```ts
import AiAssistant from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'

app.use(AiAssistant, {
  baseUrl: '/ai-assistant',
  locale: 'zh',
  theme: 'auto',
  autoMountToBody: true,
  formAutoFill: true,
})
```

在业务应用已有的 `app.mount(...)` 之前注册。此例会全局挂载一个悬浮球；如果想由布局控制挂载位置，移除 `autoMountToBody`，在根模板中放置一次 `<AiAssistant />`。通过同源网关访问时，可由网关验证登录并向上游注入助手访问令牌；直接访问已启用令牌校验的助手服务时，需通过 `accessToken` 传入该服务认可的令牌。

Web Component：

```ts
import '@ai-assistant/vue/wc'
import '@ai-assistant/vue/dist/style.css'
```

```html
<ai-assistant
  base-url="/ai-assistant"
  tenant-id="tenant-a"
  locale="zh"
></ai-assistant>
```

Web Component 复用同一后端、认证头、租户头和 SSE 契约。完整配方见[前端集成文档](docs/guide/frontend-recipes.md)。

### 切换账号和停止请求

使用 Cookie 登录的宿主也要显式通知小助手切换账号。将下方配置用于上面的 Vue 注册步骤，避免重复注册。每次登录、退出或权限范围改变时更新 `scopeKey`，可使用一个只在当前页面递增的序号。它只在本地触发清理，不入请求，也不能授予权限。

```ts
import { reactive } from 'vue'
import AiAssistant, { type AiAssistantOptions } from '@ai-assistant/vue'
import '@ai-assistant/vue/dist/style.css'

let login = 0
const options = reactive<AiAssistantOptions>({
  baseUrl: '/ai-assistant', autoMountToBody: true, locale: 'zh', scopeKey: String(login),
})
app.use(AiAssistant, options)

// 在宿主登录状态变更时调用。使用 Cookie 的项目可以省略两个参数。
function changeLogin(tenantId?: string, accessToken?: string) {
  options.tenantId = tenantId
  options.accessToken = accessToken
  options.scopeKey = String(++login)
}
```

Web Component 对应 `scope-key` 属性，例如 `element.setAttribute('scope-key', '2')`。请勿把密钥或个人信息放入范围标识。后端仍需独立验证登录和资源权限。知识接口继续使用宿主核验的身份。

- **兼容性**　设置 `accessToken`、`tenantId`、`scopeKey` 或 `knowledge.scopeKey` 的组件只在当前实例内保存会话、输入历史和模型连接，忽略浏览器里旧的共享记录，即使启用了 `persistHistory`。原记录不会被删除。切换这些值或 `baseUrl`（含刷新令牌）会清空当前对话、待确认预览和撤销记录。切换后当前实例持续使用内存，避免退出时写回共享存储。普通静态配置需要重新挂载才能可靠切换。
- **自建界面**　在 Vue 的 `setup()` 中用 `const assistant = useAiAssistant()`，将停止按钮绑定到 `assistant.cancel`。上传会携带配置的租户标识。取消会丢弃未完成内容，保留已完成的结果。底层 `postChat` 也可用第 5 个参数传入 `AbortSignal`。客户端停止不会撤销已完成的服务端操作。
- **本地复核**　在 `ai-assistant-ui` 中运行 `npm ci`、`npm run typecheck`、`npm run build:publish` 和 `npm run smoke:package -- --check-playground`。安装包检查会对主入口及 `/core` 执行[身份切换和取消测试](e2e/host-scope.mjs)。[浏览器用例](e2e/tests/login-scope.spec.ts)覆盖模型发现乱序、重复打开面板、登录切换和过期确认。示例均为本地源码构建，未发布到公共包仓库。

### 用 Vue SDK 检索已授权的资料

使用当前源码打出的 Vue 包和已启用知识库的服务。以下例子假设页面通过同源登录会话访问后端。组件卸载或用户停止时可调用 `controller.abort()` 取消这次请求。

```ts
import { searchKnowledge, submitKnowledgeIngestion } from '@ai-assistant/vue/core'

const baseUrl = '/ai-assistant'
const controller = new AbortController()
const result = await searchKnowledge(
  baseUrl,
  { query: '上海住宿标准', collection: 'travel', asOf: '2025-07-01' },
  { signal: controller.signal },
)
const sources = result.evidence.map(({ sourceName, version, text }) => ({ sourceName, version, text }))

// 仅在用户明确确认上传后调用。每次新操作使用新键，同一操作的重试复用原键。
export function enqueueConfirmedFile(file: File, idempotencyKey: string) {
  return submitKnowledgeIngestion(baseUrl, file, { collection: 'travel', idempotencyKey })
}
```

从包根或 `/core` 可导入下列方法。不要把浏览器传入的租户、用户 ID 或模型凭据当成知识库身份。客户端只携带同源会话，可另传 `token`，并拒绝自动跟随重定向。

| 操作 | 方法 |
| --- | --- |
| 制度问答 | `answerKnowledge` |
| 能力、列表、检索 | `fetchKnowledgeCapabilities`、`listKnowledgeDocuments`、`searchKnowledge` |
| 同步上传、替换或删除 | `uploadKnowledgeDocument`（替换时传 `replaceId`）、`deleteKnowledgeDocument` |
| 异步入库 | `submitKnowledgeIngestion`、`listKnowledgeIngestions`、`getKnowledgeIngestion`、`cancelKnowledgeIngestion` |

收到 202 后请按任务 ID 查询进度，只有 `succeeded` 表示已完成。中止浏览器请求不会撤销已受理的任务。用户确认停止后，再显式调用 `cancelKnowledgeIngestion`。若返回 `failed` 且 `failureCode` 为 `commit_uncertain`，先核对列表、版本及可能返回的文档回执。客户端不会自动重传。响应状态、集合或引文位置与请求或契约冲突时会抛出 `AiAssistantApiError`，错误码为 `INVALID_KNOWLEDGE_RESPONSE`。

本地执行 678 项 Vue 测试全部通过，独立安装包在 `strict: true`、`skipLibCheck: false` 下通过检查。实际安装包连接本地 Tomcat，使用测试宿主身份验证了上传、版本替换、日期过滤、删除、异步重试与冲突。未验证生产身份系统。已发布的历史包需另行核对。

复验时先在 `ai-assistant-ui` 运行 `npm run build:publish` 和 `npm run smoke:package -- --prepare-knowledge`。将输出的 `ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT` 设为当前测试进程的同名环境变量，在仓库根运行 `mvn -f ai-assistant-server/pom.xml -Dtest=KnowledgeLifecycleHttpTest test`。这项可选检查需要 Node.js 22 或更新版本，并保留独立消费者临时目录供核验。

另可用实际安装包复验浏览器引文：在 `e2e` 安装锁定依赖（`npm ci`）和 Chromium（`npx playwright install chromium`），保留上述 `ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT`，并设 `ASSISTANT_TEST_KNOWLEDGE_WIDGET=true`。从根目录运行 `mvn -f ai-assistant-server/pom.xml -Dtest=KnowledgeCitationWidgetHttpTest test`。它用本机 Starter 和合成文件索引验证 UTF‑16 原文高亮、审核期间替换资料后拒绝旧引文，以及浏览器不保存私有问答。模型生成和复核仅使用环回固定回包，不衡量真实模型准确率、时延或生产可用性。

### 验证 Vue 发布包的类型

在 `ai-assistant-ui` 目录依次运行 `npm ci`、`npm run build:publish` 和 `npm run smoke:package`。
构建会校验 `dist/types/api-generated.d.ts` 与源码中的 OpenAPI 声明逐字节一致。最后一条命令将实际的 `.tgz` 安装到临时项目，检查 8 个公开入口的 ESM 和 CommonJS 解析，并用 `strict: true`、`skipLibCheck: false` 编译消费端示例。它不启动浏览器或调用模型。

在自己的 Vue 3 项目中试用时，先在 `ai-assistant-ui` 运行 `npm pack`，再到宿主项目运行 `npm install <生成的 .tgz 路径>`。例如，下面的代码可在已配置同源代理的宿主页面中发送首问。

```ts
import { postChat, type ChatPayload } from '@ai-assistant/vue/core'

const question: ChatPayload = { text: '你好', action: 'chat' }
const reply = await postChat('/ai-assistant', question)
if (!reply.success) throw new Error(reply.error || '首问失败')
console.log(reply.result)
```

本地实测 20 项文件路径检查通过，6 个入口均可解析。使用 Vue 3.5.46 和 TypeScript 5.9.3 的独立项目编译上述示例，严格检查零错误。修复前后包内的 JS 和 CSS 内容一致。

本次修复适用于当前源码构建的包。已发布的同版本号包可能缺少 OpenAPI 声明或 `/wc` 类型导出，分别触发 `TS2307` 或 `TS7016`。遇到这两种错误时，请核对宿主实际安装的包，保留严格类型检查。Web Component 入口会注册自定义元素，在服务端渲染项目中请只在浏览器端导入。

### 在预览中修正日期和金额

宿主启用 `formAutoFill` 后，输入 `/fill` 加上键值对，或从加号选择填表。先检查“当前值”和“新值”，重新勾选修正过的项目，再点击“填入”。按 Esc 可取消。

![出差申请预览将无效日期和混合数量标为待修正，另外显示预算金额的实际写入值](docs/assets/form-review.png)

- 对原生 `date`、`datetime-local`、`time` 和 `number` 字段，预览和确认共用转换规则。不存在的日期、范围、“2人3晚”、百分比或带数量级的金额不会直接写入。“全选可填项”会跳过这些项目。可在预览中改成一个日期或单个数值。
- `2024年2月29日` 会显示为 `2024-02-29`，`￥1,280.50` 会显示为 `1280.50`。本地日期时间保留时分秒，不做时区换算。填写金额小数时，宿主应设置合适的 `step`。不会自动换算币种或单位。
- 改换目标字段后应重新勾选。已映射到密码控件的新旧值在预览中遮蔽，并且只能逐项勾选。请勿将密码或其他凭据粘贴到聊天输入框。
- 填入后的 15 秒内可撤销仍属于本次操作的值。手动修改、目标替换、标签或限制变化时会跳过相应字段。撤销不回滚宿主已保存到服务器的业务数据。

本地源码构建通过 761 项 Vue 测试、27 项 Chromium 用例和 8 项独立 Playground 测试。合成表单覆盖窄屏、取消、目标替换、手动修改与撤销。未验证第三方自定义控件或真机键盘，未发布新版依赖。

### 核对下拉选项、单选和复选组

在支持原生表单的页面开启 `formAutoFill`，例如 `formAutoFill: { target: '#expense' }`。试着输入以下内容。

```text
/fill 交通方式: 高铁、出租车
餐食: 面包、未知
部门: 销售
```

![填表预览显示原有的交通组合，并提示核对未知餐食及两个同名的销售部门](docs/assets/form-choices.png)

1. 点“待修正”可直接定位到有疑问的字段。选项多时，展开“重新选择”，按名称或编号搜索。两个部门都叫“销售”时，核对编号后再选。Esc 先清空当前搜索或收起选项，再退出预览。
2. 对复选组和多选下拉框，核对**整组新值**。例如选择“面包、牛奶”将替换原有的“水果”。只匹配到部分内容、重复、禁用或有多种解释时，整组跳过。改选后要重新勾选，再点“填入”。
3. 同一页面有多组同名选项时，给分区设置 `data-ai-fillable` 和 `aria-label`，例如“员工”和“访客”。请先选择填入位置。助手不会请模型代选同分的目标。
4. 填入后 15 秒内可撤销原生控件的变更。已经手动修改的组合会保留。若本次全部失败且上一次填入仍可撤销，按钮显示“撤销上次填入”。

本地源码构建通过 837 项 Vue 测试和 33 项 Chromium 交互用例，包含 360 像素窄屏、500 个门店选项、纯键盘指定分区和宿主阻止点击。实际安装包通过严格 TypeScript 检查，独立 Playground 8 项通过。使用合成表单和模拟接口，未发布新版依赖。

宿主关闭填表时旧预览失效。复选组通过逐个原生点击更新，遇到拦截时仅在控件归属、权限和内容仍允许时尝试恢复。宿主已保存的业务操作、卸载后的半途变更或自定义状态需要宿主处理。单选组最初没有选中项时，撤销可清除原生选中状态，受控组件的响应式数据还需宿主核对。

### 表格先补行，再确认填值

粘贴表格会先打开预览。行数不足时，用户可以只填已有行，也可以先同意补空行，核对更新后的预览再确认填值。手动纠正映射只影响对应行。确认和撤销时，助手会跳过已移出表单、变成只读或被用户改过的字段。

**升级已有表单**　只配置 `onAddRow` 时，粘贴不再触发补行。需要补行的项目还要接入 `onRowsMissing`，在用户同意后调用该次请求的 `confirm()`。每次 `onAddRow` 只追加一行，并等待页面渲染完成。

下面的 Vue 3 示例沿用已有宿主应用。在 `app.mount(...)` 之前调用一次 `installAssistant(app)`，用它替换前面的插件注册。

```ts
import { nextTick, ref, type App } from 'vue'
import AiAssistant, { type AiAssistantOptions } from '@ai-assistant/vue/core'
import '@ai-assistant/vue/dist/style.css'

let nextId = 1
export const rows = ref([{ id: nextId, name: '', city: '' }])

export function installAssistant(app: App) {
  const options: AiAssistantOptions = {
    baseUrl: '/ai-assistant',
    autoMountToBody: true,
    formAutoFill: {
      target: '#customer-form',
      tableMode: {
        async onRowsMissing({ count, signal, confirm }) {
          if (!signal.aborted && window.confirm(`需要新增 ${count} 个空行，继续吗？`)) {
            await confirm()
          }
        },
        async onAddRow() {
          rows.value.push({ id: ++nextId, name: '', city: '' })
          await nextTick()
        },
      },
    },
  }
  app.use(AiAssistant, options)
}
```

在页面组件中导入同一个 `rows`，为每条记录保留唯一、稳定的行标识。

```vue
<form id="customer-form">
  <div v-for="row in rows" :key="row.id" :data-ai-fillable-row="row.id">
    <input v-model="row.name" name="name" aria-label="姓名" />
    <input v-model="row.city" name="city" aria-label="城市" />
  </div>
</form>
```

取消或更换预览会使旧的补行请求失效，后续调用停止。已添加的空行和已开始的宿主异步操作需由宿主自行撤回。不同业务记录不要复用同一行标识。同一表单内的单选框按 `name` 互斥，跨行时请按行设置不同的组名，否则助手会拒绝写入该组。

本地使用合成表单验证。三个表单测试文件中的 120 项用例，在修改前有 45 项失败，修改后全部通过。该分支的 641 项 UI 测试全部通过。宿主自定义组件、异步保存和真实业务数据仍需在接入项目中单独验证。

## 稳定能力

- 同步聊天、翻译、摘要与 SSE 流式响应。
- 统一结构化错误、request id、超时、取消和重试反馈。
- `X-AI-Token`、`X-Tenant-Id`、CORS、SSRF、上传限制、PII 遮罩、注入告警和限流基线。
- Java Client、Vue 插件、Composable 与 `<ai-assistant>` Web Component。
- 多轮 Function Calling 执行循环；业务工具 Schema、权限和副作用控制由宿主负责。
- 健康、存活、就绪、运行时配置摘要、可选指标与 tracing 支持。

## 安全边界

模型在助手界面配置时，后台无需填写模型连接参数。对外部署前至少配置服务访问令牌和 CORS：

```text
AI_ASSISTANT_ACCESS_TOKEN=<高强度随机值>
AI_ASSISTANT_ALLOWED_ORIGINS=https://your-frontend.example
AI_ASSISTANT_ALLOW_QUERY_TOKEN_AUTH=false
```

只有后端需要提供统一模型时，才填写可选的 `AI_ASSISTANT_PROVIDER`、`AI_ASSISTANT_API_KEY`、`AI_ASSISTANT_BASE_URL` 和 `AI_ASSISTANT_MODEL`。未绑定登录范围的组件会在当前浏览器保存模型连接。使用共享设备时，请在首次挂载前[设置登录范围](#切换账号和停止请求)。

`X-Tenant-Id` 只建立请求级租户上下文，不能代替宿主的登录、RBAC 和资源所有权检查。上线前逐项执行[生产检查清单](docs/guide/production-checklist.md)。

## 模块

| 模块 | 作用 |
| --- | --- |
| `ai-assistant-server` | Spring Boot Starter 与核心服务 |
| `ai-assistant-service` | 独立运行的 Spring Boot 服务与 Docker 镜像 |
| `ai-assistant-client` | Java Client |
| `ai-assistant-ui` | `@ai-assistant/vue`、Composable 与 Web Component |
| `ai-assistant-vue-playground` | Demo / Form Fill Playground |
| `ai-assistant-demo` | 最小 Starter 宿主与真实 HTTP 集成测试 |
| `ai-assistant-observability-support` | 可选 OpenAPI、Tracing 与日志桥接 |
| `e2e` | Playwright 浏览器验收 |
| `docs` | VitePress 文档站 |

### Observability support

`ai-assistant-observability-support` 是可选支持包：OpenAPI 可作为 direct dependency 接入；Tracing 和 JSON logging 都是 optional 桥接，不会由基础 Starter 自动引入。Starter-only 与支持包接入方式见[可观测性快速开始](docs/guide/observability-support-quick-start.md)。

## 开发验证

推荐环境：Windows 11、Linux 或 macOS；JDK 21；Maven 3.9+；Node.js 22 + npm；需要容器验证时使用 Docker Compose v2。首次安装需要访问 Maven/npm 镜像。

```bash
# 后端全部模块
mvn test

# Java Client 发布前验证
mvn -f ai-assistant-client/pom.xml verify

# Vue：lint、格式、测试与发布构建
cd ai-assistant-ui
npm ci
npm run lint
npm run format:check
npm test
npm run build:publish

# Playground
cd ../ai-assistant-vue-playground
npm ci
npm run typecheck
npm test
npm run build

# 文档
cd ../docs
npm ci
npm run build

# 浏览器 E2E
cd ../e2e
npm ci
npx playwright install chromium
npm test
```

### 离线检查业务评测集

在采集业务答案前，先用 [JSONL 样例和评测规范](evaluation/business-v2/v1/README.md) 检查数据结构、跨集合重复、复核人和授权范围。请使用 Python 3.11 或更高版本，并确保系统或 Python 环境提供 IANA 时区数据。工具不访问数据库或模型。

```bash
python -B evaluation/business-v2/v1/validator.py evaluation/business-v2/v1/examples.jsonl
python -B -m unittest discover -s evaluation/business-v2/v1 -p "test_*.py"
python -B evaluation/business-v2/v1/readiness.py evaluation/business-v2/v1/examples.jsonl
```

5 条合成样例的结构校验通过。最后一条命令预期返回退出码 1，因为样例中可计入独立业务验收的记录为 0。正式保留集需至少 1,000 条经授权、脱敏和独立复核的业务场景，其中纯数据库和纯知识库各至少 300 条。验收前请冻结保留集和对应的数据、资料快照。重复的复核人 ID 无法靠附加换行通过校验。

检查真实样本时请将示例路径替换为受控存储中的脱敏数据路径，不要将其提交到仓库。工具只能检查本地声明，人员独立性、实际审批和答案准确性仍需另外核实。

### 对照实际执行结果

在仓库根目录运行 `python -B -m unittest discover -s evaluation/business-v2/v1 -p "test_*.py"`。本阶段 141 项测试通过。以下工具从标准输入读取脱敏的观测记录，输出汇总计数。先核对场景文件的 SHA-256 和实际权限范围，再查看失败项。缺失、超时、拒绝和取消不能从总数中删掉。

| 要核对的内容 | 输入格式与命令 |
| --- | --- |
| 数据库表格、口径版本和金额精度 | [数据库](evaluation/business-v2/v1/DB_COMPARISON.md) |
| 排序、证据版本与 UTF-16 引文位置 | [知识库](evaluation/business-v2/v1/KB_COMPARISON.md) |
| 路由混淆和没有有效预测的请求 | [意图](evaluation/business-v2/v1/INTENT_COMPARISON.md) |
| 每轮条件和任务切换 | [多轮](evaluation/business-v2/v1/MULTITURN_COMPARISON.md) |
| 同次执行的数据库和知识库结果 | [混合任务](evaluation/business-v2/v1/MIXED_COMPARISON.md) |

用本地集成候选生成的合成回执复验，严格引文检查接受 2 种有效回执，拒绝 15 个错字、错位或越界反例。严格检查仅适用于具备结构化引用的调用方。引用位置准确不能证明答案的主张成立，实际业务支持率仍需人工审核。

### 离线验证模拟上游

本机缓存好 Maven 依赖和插件后，可在仓库根目录用 PowerShell 运行以下回归。
临时文件只给本次测试 JVM 提供 `localhost` 解析，不修改系统 hosts。

```powershell
$testHosts = New-TemporaryFile
try {
  Set-Content -LiteralPath $testHosts.FullName -Encoding ascii -Value '127.0.0.1 localhost'
  $tests = 'AiAssistantControllerTest,FileUploadControllerTest,UpstreamConfigResolverTest,DirectUpstreamRelayClientTest'
  $guards = 'DefaultSsrfPolicyTest,AllowlistSsrfPolicyTest,SsrfPinningDnsTest,UrlFetchSafetyTest'
  mvn -o -B -ntp -f ai-assistant-server/pom.xml `
    "-Djdk.net.hosts.file=$($testHosts.FullName)" "-Dtest=$tests,$guards" test
  if ($LASTEXITCODE -ne 0) { throw '离线上游回归失败' }
} finally {
  Remove-Item -LiteralPath $testHosts.FullName
}
```

控制器和配置解析的模拟上游使用指定的测试 URI。中继测试使用数值地址，保留默认 URL 与二次地址校验，
通过内存响应验证请求路径、流式内容和错误处理。这些用例不连接真实模型服务，不能证明供应商可用性或公网 DNS 行为。

2026-12-13 在 Windows 11、JDK 21 和 Maven 3.9.16 下按上述条件离线验证，
72 项模拟上游相关测试与 32 项 URL 及 DNS 安全回归全部通过，共 104 项，零跳过。
Starter 模块的 `spotless:check` 也通过了。

更多入口：

- [快速开始](docs/guide/quick-start.md)
- [能力矩阵](docs/CAPABILITY-MATRIX.md)
- [API 文档](docs/api/index.md)
- [部署与运维](DEPLOYMENT.md)
- [安全策略](SECURITY.md)
- [性能与容量](PERFORMANCE.md)
- [故障排查](docs/guide/troubleshooting.md)
- [CHANGELOG](CHANGELOG.md)

## License

[MIT](./LICENSE) © [Hou-mingyuan](https://github.com/Hou-mingyuan)
