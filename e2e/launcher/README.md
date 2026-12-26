# 首次打开与故障恢复

这组脚本使用已安装的 Vue 压缩包、本地 Vite 和 Chromium。首问检查额外连接回环地址的 Java 演示进程。不需要业务接口、模型凭据或外网数据。

## 准备

使用 Node.js 22 或更高版本。在仓库根目录构建 SDK 和独立消费端。

```sh
cd ai-assistant-ui
npm ci
npm run build:publish
npm run smoke:package -- --check-playground --prepare-knowledge
cd ../e2e
npm ci
npx playwright install chromium
cd ..
```

已安装 Chromium 时可略过浏览器安装。下列命令中的 `<consumer>` 是日志中 `ASSISTANT_TEST_KNOWLEDGE_SDK_SCRIPT` 所在目录。验证交付包时，先按包内 README 安装 `consumer`、`consumer/playground` 和 `e2e` 的依赖并生成生产构建清单，再直接使用 `consumer` 作为路径。

```sh
node e2e/launcher/interactions.mjs "<consumer>/playground"
node e2e/launcher/benchmark.mjs "<consumer>" 20
node e2e/launcher/benchmark.mjs "<consumer>" 20 --shared-vue
```

第一条命令可在最后附加一个已存在的空目录，用于保存交互截图。请只在可信、独立的测试目录运行。脚本会核对压缩包与安装锁文件的完整性，拒绝直接链接到开发目录的 SDK。

## 操作验证

1. 用键盘和窄屏按钮取消一次仍在下载的面板，再让旧资源返回。应当不弹窗，也没有模型请求。再次打开只挂载一个面板。
2. 聚焦启动按钮，等待预加载完成。此时只允许界面资源，不应挂载面板或获取模型。
3. 延迟 Markdown 模块，在两种宽度下完成一次提问。先出现转义的纯文字，加载后正常显示加粗与代码块。图片应显示为标明域名的链接，消息中的 HTML 表单不得生效。不点击链接时外部请求应为零。
4. 让首个脚本请求返回 503。如果浏览器仍复用已失败的导入，重试后显示刷新提示。可以返回编辑。用户明确确认后才刷新，不自动发送问题。报告中的 `manualRefresh` 表示是否出现了该恢复分支。

## 复验 README 示例

在源码仓库根目录运行以下命令，使用一个尚不存在、父目录没有 `node_modules` 的输出路径。脚本会取出根目录 README 中的 Vue 组件，复制已验证的 SDK 压缩包，并从消费端锁文件选取相同的开发工具版本。生成最小锁文件后再单独安装。

```sh
node e2e/launcher/prepare-quickstart.mjs "<consumer>" "<output>"
cd "<output>"
npm install --package-lock-only --ignore-scripts --no-audit --no-fund
npm ci --ignore-scripts --no-audit --no-fund
npm run typecheck
npm run build
```

按生成目录中的 README 启动本机演示后端。回到源码仓库根目录，执行 `node e2e/launcher/first-question.mjs "<output>" "<output>/ai-assistant-vue-1.0.1.tgz" 8080`。请按实际版本和本机演示端口调整命令。浏览器会核对点击前没有业务请求，点击后只调用一次模型发现，明确发送后只调用一次流式接口，且可见回答带有对应的演示标记。

## 比较口径

- 使用同一份压缩包与同一宿主页。空白对照、直接导入 core 与样式、手写动态导入、公开启动器都用生产配置构建。每种方式先做一轮预热，随后轮换顺序，每轮新建浏览器上下文。
- 第一种模式让 Vite 正常打包 Vue。第二种模式让四个页面通过相同的本地 import map 使用同一个 Vue 运行时。两组各自扣除自己的宿主页基础体积，避免把共享 Vue 当作助手的节省量。
- `beforeOpenGzip` 统计点击之前实际请求的 JS 与 CSS 响应体，以 gzip 级别 9 压缩，单位为字节。`addedGzip` 是扣除同组空白对照后的增量。`initialAddedRatio` 是直接加载与启动器的增量之比。它不代表整页体积、加载时间、模型速度或业务效率。
- 点击到输入计时从点击事件开始，到首个确认输入框已显示、获得焦点且可写入的动画帧结束。随后实际填入文字并断言内容与组件数量。手写延迟加载和启动器还各自单独测量完成预加载后的点击。预加载用时不计入该次点击。
- 报告保留各次采样。P50 与 P95 取排序后的最近秩。测试无带宽模拟，使用桌面 Chromium 与减少动态效果设置，结果受主机负载影响。未衡量真实手机键盘、生产网络或模型首字时间。
