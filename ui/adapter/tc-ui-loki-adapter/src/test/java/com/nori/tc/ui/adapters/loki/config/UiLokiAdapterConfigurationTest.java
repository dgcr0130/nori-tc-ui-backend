package com.nori.tc.ui.adapters.loki.config;

import com.nori.tc.ui.core.ai.source.TcAiLogPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UiLokiAdapterConfigurationTest {
    private static final String BASE_URL = "tc.ui.ai.loki.base-url=";
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(UiLokiAdapterAutoConfiguration.class));

    @Test
    void startsWithDefaultsAndNoPortWhenNotConfigured() {
        runner.withPropertyValues("nori.ai.integration.enabled=true").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(TcAiLogPort.class).doesNotHaveBean(UiLokiSourceConfiguration.class);
            assertEquals(new UiLokiProperties("", "tc", 720, 8000), context.getBean(UiLokiProperties.class));
        });
    }

    @Test
    void bindsEveryProperty() {
        runner.withPropertyValues("tc.ui.ai.loki.base-url=http://loki.test:3100", "tc.ui.ai.loki.namespace=tc-test",
                "tc.ui.ai.loki.retention-hours=24", "tc.ui.ai.loki.request-timeout-ms=100")
                .run(context -> assertEquals(new UiLokiProperties("http://loki.test:3100", "tc-test", 24, 100), context.getBean(UiLokiProperties.class)));
    }

    /** 배포 설정이 빈 환경 변수를 넘기면 값이 있는 것이 아니라 비어 있는 것입니다. */
    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void blankAddressMeansNotConfigured(String address) {
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + address)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(UiLokiSourceConfiguration.class));
    }

    @Test
    void sourceConfigurationNeedsBothTheAddressAndTheAiIntegration() {
        var configured = runner.withPropertyValues(BASE_URL + "http://loki.test");
        configured.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(UiLokiSourceConfiguration.class));
        configured.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(UiLokiSourceConfiguration.class).hasSingleBean(TcAiLogPort.class));
    }

    @Test
    void addressWithoutAnHttpSchemeStopsStartup() {
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + "loki.test:3100")
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tc.ui.ai.loki.retention-hours=0", "tc.ui.ai.loki.request-timeout-ms=-1"})
    void nonPositiveLimitsStopStartup(String property) {
        runner.withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }
}
