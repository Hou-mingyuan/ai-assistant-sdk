package com.aiassistant.autoconfigure;

import com.aiassistant.config.AiAssistantProperties;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * Spring Boot 自动配置入口：classpath 含 WebClient 时激活，无需预先配置服务端模型或 API Key。 前端可随请求传入模型配置，由后端解析和转发。
 *
 * <p>Refactor (T2)：原本 909 行单文件已按职能拆为 7 份兄弟 Configuration，通过 {@link Import} 聚合：
 *
 * <ul>
 *   <li>{@link AiAssistantLlmAutoConfiguration} ——
 *       ChatCompletionClient、LlmService、ToolRegistry、ModelRouter、Agent、Resilience4j
 *   <li>{@link AiAssistantWebAutoConfiguration} —— 全部
 *       Controller、CORS、ExceptionHandler、Capabilities、Plugin、MCP、WebSocket、i18n
 *   <li>{@link AiAssistantSecurityAutoConfiguration} —— 全部
 *       Filter（Auth/Tenant/Sse/RequestId/Tracing/ApiVersion/RateLimit/Redis），ContentFilter、Rbac、Audit
 *   <li>{@link AiAssistantRagAutoConfiguration} —— VectorStore、EmbeddingProvider、RagService（按
 *       ai-assistant.rag-enabled 启用）
 *   <li>{@link AiAssistantStorageAutoConfiguration} ——
 *       SessionStore（Redis/内存）、ConversationMemoryProvider（Redis &gt; JDBC &gt;
 *       内存）、TokenUsageTracker、Webhook
 *   <li>{@link AiAssistantObservabilityAutoConfiguration} ——
 *       Banner、SecurityPostureAdvisor、ConnectivityChecker、Health、Metrics、EventPublisher
 *   <li>{@link AiAssistantConnectorAutoConfiguration} —— DataConnector、JDBC、URL
 *       fetch、Headless（Playwright）、HealthScheduler
 * </ul>
 *
 * <p>本类聚合 Properties 启用与各职能 Configuration，模型凭据在实际调用时解析。
 *
 * <p>宿主方应用方式不变：在 {@code spring.factories} / {@code AutoConfiguration.imports} 里仍然只引用本类， 6 个 sibling
 * Configuration 会自动跟随激活。
 */
@Configuration(proxyBeanMethods = false)
@AutoConfigureAfter(RedisAutoConfiguration.class)
@EnableConfigurationProperties(AiAssistantProperties.class)
@ConditionalOnClass(WebClient.class)
@Import({
    AiAssistantLlmAutoConfiguration.class,
    AiAssistantWebAutoConfiguration.class,
    AiAssistantSecurityAutoConfiguration.class,
    com.aiassistant.knowledge.KnowledgeConfiguration.class,
    AiAssistantStorageAutoConfiguration.class,
    AiAssistantObservabilityAutoConfiguration.class,
})
public class AiAssistantAutoConfiguration {}
