package com.aiassistant.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.aiassistant.controller.AiAssistantController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;

@ExtendWith(OutputCaptureExtension.class)
class AiAssistantMissingWebClientAutoConfigurationTest {
    private static final String WARNING =
            "AI Assistant endpoints are not registered: WebClient is missing";
    private static final String[] FIXTURE_PROPERTIES = {
        "ai-assistant.provider=demo",
        "ai-assistant.api-key=",
        "ai-assistant.warmup-enabled=false",
        "ai-assistant.knowledge.enabled=false",
        "ai-assistant.url-fetch-enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisReactiveAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration"
    };
    private final WebApplicationContextRunner servlet =
            new WebApplicationContextRunner()
                    .withUserConfiguration(TestHost.class)
                    .withPropertyValues(FIXTURE_PROPERTIES);

    @Test
    void servletWithoutWebClientWarnsOnceButDoesNotRegisterEndpoints(CapturedOutput output) {
        servlet.withClassLoader(new FilteredClassLoader(WebClient.class))
                .run(
                        ctx -> {
                            assertThat(ctx).hasNotFailed();
                            assertThat(ctx).doesNotHaveBean(AiAssistantController.class);
                        });
        assertThat(StringUtils.countOccurrencesOf(output.getAll(), WARNING)).isOne();
        assertThat(output.getAll()).contains("spring-boot-starter-webflux");
    }

    @Test
    void servletWithoutWebClientWarnsAtStartupEvenWithGlobalLazyInitialization(
            CapturedOutput output) {
        servlet.withClassLoader(new FilteredClassLoader(WebClient.class))
                .withInitializer(
                        context ->
                                context.addBeanFactoryPostProcessor(
                                        new LazyInitializationBeanFactoryPostProcessor()))
                .run(
                        ctx -> {
                            assertThat(ctx).hasNotFailed();
                            assertThat(ctx).doesNotHaveBean(AiAssistantController.class);
                        });
        assertThat(StringUtils.countOccurrencesOf(output.getAll(), WARNING)).isOne();
    }

    @Test
    void servletWithWebClientStillRegistersEndpointsWithoutWarning(CapturedOutput output) {
        servlet.run(
                ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(AiAssistantController.class);
                });
        assertThat(output.getAll()).doesNotContain(WARNING);
    }

    @Test
    void nonWebContextIsSilent(CapturedOutput output) {
        new ApplicationContextRunner()
                .withUserConfiguration(TestHost.class)
                .withPropertyValues(FIXTURE_PROPERTIES)
                .withClassLoader(new FilteredClassLoader(WebClient.class))
                .run(ctx -> assertThat(ctx).hasNotFailed());
        assertThat(output.getAll()).doesNotContain(WARNING);
    }

    @Test
    void reactiveContextIsSilent(CapturedOutput output) {
        new ReactiveWebApplicationContextRunner()
                .withUserConfiguration(TestHost.class)
                .withPropertyValues(FIXTURE_PROPERTIES)
                .withClassLoader(new FilteredClassLoader(WebClient.class))
                .run(ctx -> assertThat(ctx).hasNotFailed());
        assertThat(output.getAll()).doesNotContain(WARNING);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class TestHost {}
}
