# 试发首问

这个目录可以单独复制。内含本次构建的 Vue 压缩包、项目锁文件和从 SDK 根目录 README 提取的完整组件。需要 Node.js 22 或更高版本。使用已有后端时，请先核对 `vite.config.ts` 里的本地代理地址。

1. 在完整验收包根目录另开一个终端。用 JDK 21 启动只监听回环地址的演示服务。若 8080 端口正在使用，请先为本例选择独立的空闲端口并同步修改代理设置。

```sh
java -jar reactor/ai-assistant-service/target/ai-assistant-service-1.0.1.jar --server.address=127.0.0.1 --server.port=8080 --ai-assistant.provider=demo --ai-assistant.api-key= --ai-assistant.access-token= --ai-assistant.database.enabled=false --ai-assistant.knowledge.enabled=false
```

2. 在本目录运行以下命令。

```sh
npm ci --ignore-scripts --no-audit --no-fund
npm run typecheck
npm run dev
```

3. 在浏览器打开终端给出的本地地址，点击“问小助手”，输入“你好”并发送。带有 `DEMO MODE` 标记的回复表示链路已连接。演示模式只用于连通性检查。不要输入真实业务数据。

用完后在两个终端分别按 Ctrl+C。此示例不开启持久化会话，不要求模型密钥。接入实际业务时，请用经过认证的网关、明确的允许来源和服务端用户身份。请勿把个人模型密钥写进前端。
