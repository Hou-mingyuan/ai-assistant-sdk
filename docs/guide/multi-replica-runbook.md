# 多副本上线 Runbook

当独立服务以多副本（Helm `replicaCount > 1` / `autoscaling` / `docker compose --scale`）部署时，进程内状态会在副本间不一致。本页给出从「接 Redis」到「上线核对、故障演练、回滚」的完整操作手册。

配置项扫描可配合 [多实例部署配置 Lint](./multi-replica-lint.md)；K8s 细节见 [Kubernetes 指南](./kubernetes.md)；上线前安全/运维项见 [生产上线清单](./production-checklist.md)。

## 0. 最大的坑：镜像必须自带 Redis 依赖

发布镜像 `ai-assistant-service` **不自带** `spring-boot-starter-data-redis`（它在 starter 里是 `optional`）。因此：

- 直接用官方镜像 + Helm `redis.enabled=true` **无效**：classpath 没有 Redis → 没有 `StringRedisTemplate` bean → 所有状态仍走进程内内存。
- 必须**自建一个包含 Redis 依赖的镜像**才能真正启用跨副本（最简单：用内置 `redis` Maven profile，见第 2 节）。

Helm chart 内置了一个 `helm test` 守卫，会在 `redis.enabled=true` 时调用 `/runtime/config` 断言存储确实是分布式，揪出这种「静默回退内存」：

```bash
helm test <release>
```

## 1. 接 Redis 后哪些自动变分布式

只要镜像含 Redis 依赖且配置了 `spring.data.redis.*`（存在 `StringRedisTemplate` bean），以下能力自动切换；无需额外开关：

| 能力 | Redis 就绪后 | Redis key 命名 | 类型 |
| --- | --- | --- | --- |
| 限流（滑动窗口） | ✅ 自动 | `ai-rl:{client}:{action}` | ZSET |
| 会话存储 | ✅ 自动 | `ai-session:{ownerKey}` | Hash |
| 会话记忆 | ✅ 自动 | `ai:memory:{memoryKey}:messages` / `:facts` | String（TTL 24h） |
| 配额 / 用量 | ✅ 自动 | `ai-usage:quota` / `ai-usage:u:{tenant}:{date}` / `ai-usage:r:{tenant}:{date}` / `ai-usage:tenants` / `ai-usage:g` | Hash / String / Set |

自动装配的 Redis 会话存储在后端不可用时返回 503，调用方应保留已有会话列表和草稿。直接使用旧的单参数 `RedisSessionStore` 构造函数时，仍沿用原有降级行为。宿主手动装配时可选 `new RedisSessionStore(redisTemplate, true)` 来报告错误。普通记忆读取失败时使用临时空记忆，明确删除已保存会话时则向调用方报告失败。限流和配额仍需由网关设置硬上限。

HTTP 入口使用 `ConversationOwner` 从已认证租户和个人身份生成 `ownerKey`，再按会话编号生成 `memoryKey`。旧的令牌、IP 和原始会话编号不作为后备键。请统一升级所有副本，避免在同一用户流量中混用新旧键。手动迁移前必须核实归属。跨副本缓存失效与历史数据保留由宿主负责。

## 2. 依赖（让镜像 / 宿主含 Redis 支持）

### 独立服务镜像：用内置 `redis` Maven profile（推荐）

服务模块自带一个 `redis` profile，激活后才把 `spring-boot-starter-data-redis` 打进产物；默认不打包，镜像足迹不变。

```bash
# 构建可运行 jar
mvn -Predis package

# 构建含 Redis 的镜像（Dockerfile 暴露了 MAVEN_ARGS 构建参数）
docker build --build-arg MAVEN_ARGS=-Predis -t ai-assistant-service:redis .
```

docker compose 里可在 `build.args` 传 `MAVEN_ARGS`：

```yaml
services:
  ai-assistant:
    build:
      context: .
      args:
        MAVEN_ARGS: -Predis
```

### Starter 集成到自己的 Spring Boot 后端

在宿主工程 pom 直接加依赖：

```xml
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-data-redis</artifactId>
</dependency>
```

> 构建好后，用第 6 节的 `helm test <release>` 或 `/runtime/config` 的 `storage.distributed` 字段确认 Redis 真的接上了。

## 3. application.yml（Starter 集成）

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST:redis}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD:}
      database: 0
      timeout: 2s
      lettuce:
        pool: { max-active: 16, max-idle: 8, min-idle: 2 }
ai-assistant:
  rate-limit-distributed: true   # 默认 true，显式写上更清楚
  rate-limit: 60                 # 跨副本每分钟总额
server:
  shutdown: graceful
```

## 4. 环境变量（独立服务 / compose）

```bash
SPRING_DATA_REDIS_HOST=redis
SPRING_DATA_REDIS_PORT=6379
SPRING_DATA_REDIS_PASSWORD=...
AI_ASSISTANT_RATE_LIMIT=60
AI_ASSISTANT_RATE_LIMIT_DISTRIBUTED=true
```

## 5. Helm values（多副本）

```yaml
replicaCount: 3                 # 或 autoscaling.enabled: true
image:
  repository: <你自建的含-redis镜像>   # 不能用不含 redis 依赖的官方镜像
  tag: <版本>
redis:
  enabled: true                 # 注入 SPRING_DATA_REDIS_HOST/PORT
  host: redis-master
  port: 6379
env:
  AI_ASSISTANT_ALLOWED_ORIGINS: https://app.example.com
  AI_ASSISTANT_RATE_LIMIT: "60"
  AI_ASSISTANT_RATE_LIMIT_DISTRIBUTED: "true"
secrets:
  apiKey: <provider key>
  accessToken: <接口鉴权 token>
autoscaling:
  enabled: true
  minReplicas: 3
  maxReplicas: 8
```

Redis 密码建议走 Secret，不要写进 values 明文。

## 6. 上线前核对清单

1. **启动日志**：`kubectl logs` 搜 `multi-replica`。理想状态是 `TOKEN_USAGE / SESSION / CONVERSATION_MEMORY` 三条告警都消失。
2. **存储后端自检**：调 `/runtime/config`，确认 `storage.distributed` 为 `true`：

```bash
curl -s -H "X-AI-Token: $TOKEN" \
  http://<host>/ai-assistant/runtime/config | grep '"distributed":true'
```

3. **redis-cli 看到 key**（打几个请求后）：

```bash
redis-cli --scan --pattern 'ai-rl:*'         # 限流 ZSET
redis-cli --scan --pattern 'ai-session:*'    # 会话
redis-cli --scan --pattern 'ai:memory:*'     # 记忆
redis-cli HGETALL 'ai-usage:quota'           # 配额
redis-cli HGETALL "ai-usage:u:<tenant>:$(date +%F)"
```

4. **跨副本验证**。同一已验证用户在副本 A 创建的会话应可在副本 B 读取。换用户或租户后，列表中不应出现原会话，按编号读取、更新或删除应返回 404。没有个人身份时应收到 401。再确认限流和配额在副本间共享。

从源码根目录执行 `mvn -pl ai-assistant-server -am -Dtest=RedisCrossReplicaE2ETest -Dsurefire.failIfNoSpecifiedTests=false test`。默认使用 Redis 7 Testcontainers。无 Docker 的开发机也可将 `ASSISTANT_TEST_REDIS_BIN` 指向可信的 Redis 7 服务端可执行文件绝对路径。测试使用随机端口、临时口令和单独目录，只绑定本机回环地址，不复用已在运行的 Redis。两种运行时均不可用时会跳过这个测试类。
5. **helm test**：`helm test <release>`，失败即说明镜像静默回退内存。

## 7. 在隔离测试中演练存储故障

```bash
mvn -pl ai-assistant-server -am \
  "-Dtest=RedisSessionStoreTest,RedisConversationMemoryProviderTest,ConversationOwnerHttpTest" \
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

::: tip
本组测试模拟存储异常，验证删除失败时保留原会话、恢复后可重试。无须停止正在运行的 Redis。另在隔离环境确认网关的兜底限流策略。请勿把服务中断显示成空列表。
:::

## 8. 回滚

- 应急回滚：`replicaCount: 1`（单副本下内存实现也一致）。
- 完全退出 Redis：`redis.enabled=false` 或换回不含 redis 依赖的镜像 → 回到每副本内存（多副本会变不一致，仅作应急）。
