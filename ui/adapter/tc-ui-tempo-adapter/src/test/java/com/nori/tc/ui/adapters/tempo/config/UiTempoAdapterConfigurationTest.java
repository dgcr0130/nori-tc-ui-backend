package com.nori.tc.ui.adapters.tempo.config;

import com.nori.tc.ui.core.ai.source.TcAiTracePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UiTempoAdapterConfigurationTest {
    private static final String BASE_URL = "tc.ui.ai.tempo.base-url=";
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(UiTempoAdapterAutoConfiguration.class));

    @Test
    void startsWithDefaultsAndNoPortWhenNotConfigured() {
        runner.withPropertyValues("nori.ai.integration.enabled=true").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(TcAiTracePort.class).doesNotHaveBean(UiTempoSourceConfiguration.class);
            assertEquals(new UiTempoProperties("", 24, 5000), context.getBean(UiTempoProperties.class));
        });
    }

    @Test
    void bindsEveryProperty() {
        runner.withPropertyValues("tc.ui.ai.tempo.base-url=http://tempo.test:3200",
                "tc.ui.ai.tempo.retention-hours=48", "tc.ui.ai.tempo.request-timeout-ms=100")
                .run(context -> assertEquals(new UiTempoProperties("http://tempo.test:3200", 48, 100), context.getBean(UiTempoProperties.class)));
    }

    /** 배포 설정이 빈 환경 변수를 넘기면 값이 있는 것이 아니라 비어 있는 것입니다. */
    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void blankAddressMeansNotConfigured(String address) {
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + address)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(UiTempoSourceConfiguration.class));
    }

    @Test
    void sourceConfigurationNeedsBothTheAddressAndTheAiIntegration() {
        var configured = runner.withPropertyValues(BASE_URL + "http://tempo.test");
        configured.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(UiTempoSourceConfiguration.class));
        configured.withPropertyValues("nori.ai.integration.enabled=true")
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(UiTempoSourceConfiguration.class).hasSingleBean(TcAiTracePort.class));
    }

    @Test
    void addressWithoutAnHttpSchemeStopsStartup() {
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + "tempo.test:3200")
                .run(context -> assertThat(context).hasFailed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"tc.ui.ai.tempo.retention-hours=0", "tc.ui.ai.tempo.request-timeout-ms=-1"})
    void nonPositiveLimitsStopStartup(String property) {
        runner.withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }
}
