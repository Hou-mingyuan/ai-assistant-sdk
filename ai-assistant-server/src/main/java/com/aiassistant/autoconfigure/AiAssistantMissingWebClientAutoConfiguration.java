package com.aiassistant.autoconfigure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;

/** Explains why a Servlet host with the Starter installed has no assistant endpoints. */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnMissingClass("org.springframework.web.reactive.function.client.WebClient")
public class AiAssistantMissingWebClientAutoConfiguration {
    private static final Logger LOG =
            LoggerFactory.getLogger(AiAssistantMissingWebClientAutoConfiguration.class);

    @Bean
    @Lazy(false)
    InitializingBean aiAssistantMissingWebClientWarning() {
        return () ->
                LOG.warn(
                        "AI Assistant endpoints are not registered: WebClient is missing. "
                                + "Add spring-boot-starter-webflux or an equivalent "
                                + "WebClient dependency to the Servlet host.");
    }
}
