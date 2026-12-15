package com.aiassistant.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class KnowledgeDateConfigurationTest {
    @TempDir Path directory;
    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(KnowledgeConfiguration.class);

    @Test
    void disabledDoesNotCreateDirectoriesOrRegisterPrivateRoutes() {
        var store = directory.resolve("unused");
        runner.withPropertyValues("ai-assistant.knowledge.directory=" + store)
                .run(
                        context -> {
                            assertThat(context)
                                    .hasNotFailed()
                                    .doesNotHaveBean(KnowledgeController.class)
                                    .doesNotHaveBean(KnowledgeIngestionController.class)
                                    .doesNotHaveBean(KnowledgeStore.class);
                            assertThat(store).doesNotExist();
                        });
    }

    @Test
    void hostIdentityResolverOwnsBothDocumentAndJobRoutes() {
        KnowledgeIdentityResolver host = request -> new KnowledgeModels.Scope("test", "user");
        enabled()
                .withBean(KnowledgeIdentityResolver.class, () -> host)
                .run(
                        context -> {
                            assertThat(context)
                                    .hasNotFailed()
                                    .hasSingleBean(KnowledgeController.class)
                                    .hasSingleBean(KnowledgeIngestionController.class)
                                    .hasSingleBean(KnowledgeIdentityResolver.class);
                            assertThat(context.getBean(KnowledgeIdentityResolver.class))
                                    .isSameAs(host);
                        });
    }

    @Test
    void defaultBusinessTimezonePreservesUtcAndRegistersTheResolverOnlyWhenEnabled() {
        runner.run(context -> assertThat(context).doesNotHaveBean(KnowledgeDateResolver.class));
        enabled()
                .run(
                        context -> {
                            assertThat(context)
                                    .hasNotFailed()
                                    .hasSingleBean(KnowledgeDateResolver.class);
                            assertThat(
                                            context.getBean(KnowledgeProperties.class)
                                                    .getBusinessTimezone())
                                    .isEqualTo("UTC");
                            assertThat(
                                            context.getBean(KnowledgeDateResolver.class)
                                                    .resolve("住宿标准", null, null)
                                                    .zone())
                                    .isEqualTo("UTC");
                        });
    }

    @Test
    void bindsBusinessTimezoneThroughTheHostOwnedKebabCaseProperty() {
        enabled()
                .withPropertyValues("ai-assistant.knowledge.business-timezone=Asia/Hong_Kong")
                .run(
                        context -> {
                            assertThat(context).hasNotFailed();
                            assertThat(
                                            context.getBean(KnowledgeProperties.class)
                                                    .getBusinessTimezone())
                                    .isEqualTo("Asia/Hong_Kong");
                            assertThat(
                                            context.getBean(KnowledgeDateResolver.class)
                                                    .resolve("住宿标准", null, null)
                                                    .zone())
                                    .isEqualTo("Asia/Hong_Kong");
                        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "Bad/Zone", "+08:00", "Asia/Not_A_City"})
    void invalidBusinessZonesFailBeforeAnyRetrievalOrModelRequest(String zone) {
        enabled()
                .withPropertyValues("ai-assistant.knowledge.business-timezone=" + zone)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void aHostProvidedResolverCanSupplyADeterministicClockWithoutBeingReplaced() {
        var host =
                new KnowledgeDateResolver(
                        Clock.fixed(Instant.parse("2025-06-30T16:30:00Z"), ZoneId.of("UTC")),
                        ZoneId.of("Asia/Hong_Kong"));
        enabled()
                .withBean(KnowledgeDateResolver.class, () -> host)
                .run(
                        context -> {
                            assertThat(context)
                                    .hasNotFailed()
                                    .hasSingleBean(KnowledgeDateResolver.class);
                            assertThat(context.getBean(KnowledgeDateResolver.class)).isSameAs(host);
                            assertThat(host.resolve("截至今天，住宿标准", null, null).asOf())
                                    .isEqualTo("2025-07-01");
                        });
    }

    private ApplicationContextRunner enabled() {
        return runner.withPropertyValues(
                "ai-assistant.knowledge.enabled=true",
                "ai-assistant.knowledge.directory=" + directory);
    }
}
