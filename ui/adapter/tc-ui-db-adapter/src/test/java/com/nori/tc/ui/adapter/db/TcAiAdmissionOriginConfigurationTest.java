package com.nori.tc.ui.adapter.db;

import com.nori.ai.integration.admission.AiAdmissionOriginStore;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class TcAiAdmissionOriginConfigurationTest {
    @Test
    void admissionOriginStoreFollowsTheExplicitDeploymentSwitch() {
        assertThat(UiDbAdapterModuleConfiguration.class.getAnnotation(Import.class).value())
                .contains(TcAiAdmissionOriginStore.class);
        var runner = new ApplicationContextRunner().withUserConfiguration(TcAiAdmissionOriginStore.class)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AiAdmissionOriginStore.class));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .withInitializer(context -> {
                    var environment = context.getEnvironment();
                    environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
                                    "NORI_AI_INTEGRATION_ADMISSIONORIGIN_ENABLED", "true",
                                    "NORI_AI_INTEGRATION_ADMISSIONORIGIN_EPOCH", "7",
                                    "NORI_AI_INTEGRATION_ADMISSIONORIGIN_SIGNINGKEY", "test-value")));
                    ConfigurationPropertySources.attach(environment);
                }).run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(AiAdmissionOriginStore.class);
                    var binder = Binder.get(context.getEnvironment());
                    assertThat(binder.bind("nori.ai.integration.admission-origin.epoch", Long.class).get()).isEqualTo(7L);
                    assertThat(binder.bind("nori.ai.integration.admission-origin.signing-key", String.class).get()).isEqualTo("test-value");
                });
    }
}
