package com.aiassistant.knowledge;

import com.aiassistant.knowledge.embedding.EmbeddingProvider;
import com.aiassistant.knowledge.rerank.KnowledgeReranker;
import com.aiassistant.service.LlmService;
import com.aiassistant.service.llm.UpstreamConfigResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.ZoneId;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Imported by the Starter; explicitly enable with ai-assistant.knowledge.enabled=true. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "ai-assistant.knowledge", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(KnowledgeProperties.class)
public class KnowledgeConfiguration {
    @Bean
    @ConditionalOnMissingBean
    public KnowledgeDateResolver knowledgeDateResolver(KnowledgeProperties properties) {
        properties.validate();
        return new KnowledgeDateResolver(
                Clock.systemUTC(), ZoneId.of(properties.getBusinessTimezone()));
    }

    @Bean
    @ConditionalOnMissingBean
    public KnowledgeIdentityResolver knowledgeIdentityResolver() {
        return KnowledgeIdentityResolver.authenticatedPrincipal();
    }

    @Bean
    @ConditionalOnMissingBean
    public KnowledgeStore knowledgeStore(KnowledgeProperties properties) {
        return new FileKnowledgeStore(properties, new ObjectMapper());
    }

    @Bean
    @ConditionalOnMissingBean
    public KnowledgeService knowledgeService(
            KnowledgeProperties properties,
            KnowledgeStore store,
            ObjectProvider<EmbeddingProvider> embeddings,
            ObjectProvider<KnowledgeReranker> rerankers) {
        return new KnowledgeService(
                properties, store, embeddings.getIfAvailable(), rerankers.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean
    public KnowledgeController knowledgeController(
            KnowledgeService service, KnowledgeIdentityResolver identities) {
        return new KnowledgeController(service, identities);
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public KnowledgeIngestionService knowledgeIngestionService(
            KnowledgeProperties properties, KnowledgeService service) {
        return new KnowledgeIngestionService(properties, service);
    }

    @Bean
    @ConditionalOnMissingBean
    public KnowledgeIngestionController knowledgeIngestionController(
            KnowledgeIngestionService service, KnowledgeIdentityResolver identities) {
        return new KnowledgeIngestionController(service, identities);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean({LlmService.class, UpstreamConfigResolver.class})
    public KnowledgeAnswerService knowledgeAnswerService(
            KnowledgeService knowledge,
            LlmService llm,
            UpstreamConfigResolver upstreamResolver,
            KnowledgeProperties properties,
            KnowledgeDateResolver dates) {
        return new KnowledgeAnswerService(knowledge, llm, upstreamResolver, properties, dates);
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(KnowledgeAnswerService.class)
    public KnowledgeAnswerController knowledgeAnswerController(
            KnowledgeAnswerService answers, KnowledgeIdentityResolver identities) {
        return new KnowledgeAnswerController(answers, identities);
    }
}
