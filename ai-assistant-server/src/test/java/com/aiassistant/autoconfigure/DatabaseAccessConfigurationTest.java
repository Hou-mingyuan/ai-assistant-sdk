package com.aiassistant.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.aiassistant.database.DatabaseAccessPolicy;
import com.aiassistant.database.DatabaseAccessSettings;
import com.aiassistant.database.DatabaseQuestions;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class DatabaseAccessConfigurationTest {
    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            AiAssistantLlmAutoConfiguration.DatabaseConfiguration.class)
                    .withPropertyValues(
                            "ai-assistant.database.url=jdbc:postgresql://127.0.0.1:1/not_connected",
                            "ai-assistant.database.username=reader");

    @Test
    void disabledUnlessExplicitlyEnabled() {
        runner.run(context -> assertThat(context).doesNotHaveBean(DatabaseQuestions.class));
    }

    @Test
    void starterBindsTheSameScopeAsTheService() {
        runner.withPropertyValues(
                        "ai-assistant.database.enabled=true",
                        "ai-assistant.database.access.tables.orders.columns=id,amount",
                        "ai-assistant.database.access.tables.orders.tenant-column=tenant_id",
                        "ai-assistant.database.access.tables.orders.user-column=owner_id")
                .run(
                        context -> {
                            assertThat(context).hasSingleBean(DatabaseQuestions.class);
                            var config = context.getBean(DatabaseAccessSettings.class);
                            assertThat(config.mode()).isEqualTo(DatabaseAccessSettings.Mode.SCOPED);
                            assertThat(config.tables().get("orders"))
                                    .isEqualTo(
                                            new DatabaseAccessSettings.Table(
                                                    Set.of("id", "amount"),
                                                    "tenant_id",
                                                    "owner_id"));
                        });
    }

    @Test
    void aMisspelledUserColumnCannotTurnIntoTenantWideReadAccess() {
        runner.withPropertyValues(
                        "ai-assistant.database.enabled=true",
                        "ai-assistant.database.access.tables.orders.columns=id,amount",
                        "ai-assistant.database.access.tables.orders.tenant-column=tenant_id",
                        "ai-assistant.database.access.tables.orders.user-colum=owner_id")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void aHostPolicyCannotBeSilentlyDisabledByAConfigurationOverride() {
        runner.withPropertyValues(
                        "ai-assistant.database.enabled=true",
                        "ai-assistant.database.access.mode=shared-reader")
                .withBean(DatabaseAccessPolicy.class, () -> subject -> null)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void supportsExplicitSharedReaderOnlyWithoutAnAdditionalPolicy() {
        runner.withPropertyValues(
                        "ai-assistant.database.enabled=true",
                        "ai-assistant.database.access.mode=shared-reader")
                .run(
                        context -> {
                            assertThat(context).hasSingleBean(DatabaseQuestions.class);
                            assertThat(context.getBean(DatabaseAccessSettings.class).mode())
                                    .isEqualTo(DatabaseAccessSettings.Mode.SHARED_READER);
                        });
    }
}
