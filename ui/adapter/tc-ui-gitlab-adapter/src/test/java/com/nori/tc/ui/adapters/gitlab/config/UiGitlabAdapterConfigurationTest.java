package com.nori.tc.ui.adapters.gitlab.config;

import com.nori.tc.ui.core.ai.source.TcAiCodePort;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

class UiGitlabAdapterConfigurationTest {
    @TempDir
    Path folder;
    private static final String BASE_URL = "tc.ui.ai.gitlab.base-url=";
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(UiGitlabAdapterAutoConfiguration.class));

    @Test
    void startsWithDefaultsAndNoPortWhenNotConfigured() {
        runner.withPropertyValues("nori.ai.integration.enabled=true").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(TcAiCodePort.class).doesNotHaveBean(UiGitlabSourceConfiguration.class);
            assertEquals(new UiGitlabProperties("", "", List.of(), 5000), context.getBean(UiGitlabProperties.class));
        });
    }

    @Test
    void bindsEveryProperty() {
        runner.withPropertyValues("tc.ui.ai.gitlab.base-url=http://gitlab.test/api/v4", "tc.ui.ai.gitlab.token-file=/run/fake/token",
                "tc.ui.ai.gitlab.projects[0].repository=repo-a", "tc.ui.ai.gitlab.projects[0].project-id=28",
                "tc.ui.ai.gitlab.projects[1].repository=repo-b", "tc.ui.ai.gitlab.projects[1].project-id=31",
                "tc.ui.ai.gitlab.projects[1].ref=release", "tc.ui.ai.gitlab.request-timeout-ms=100")
                .run(context -> assertEquals(new UiGitlabProperties("http://gitlab.test/api/v4", "/run/fake/token",
                List.of(new UiGitlabProperties.Project("repo-a", "28", "main"), new UiGitlabProperties.Project("repo-b", "31", "release")),
                100), context.getBean(UiGitlabProperties.class)));
    }

    /** 배포 설정이 빈 환경 변수를 넘기면 값이 있는 것이 아니라 비어 있는 것입니다. */
    @ParameterizedTest
    @ValueSource(strings = {"", " "})
    void blankAddressMeansNotConfigured(String address) {
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + address)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(UiGitlabSourceConfiguration.class));
    }

    /** 주소·토큰 파일·프로젝트·AI 연동이 모두 있어야 포트를 등록합니다. */
    @Test
    void portIsRegisteredOnlyWhenEverySettingIsPresent() throws IOException {
        Path token = Files.writeString(folder.resolve("token"), "fake-token-for-test\r\n");
        var settings = List.of("nori.ai.integration.enabled=true", BASE_URL + "http://gitlab.test/api/v4",
                "tc.ui.ai.gitlab.token-file=" + token, "tc.ui.ai.gitlab.projects[0].project-id=28");
        var complete = runner.withPropertyValues("tc.ui.ai.gitlab.projects[0].repository=repo-a");
        complete.withPropertyValues(settings.toArray(String[]::new))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(TcAiCodePort.class));
        for (String missing : settings) {
            complete.withPropertyValues(settings.stream().filter(setting -> !setting.equals(missing)).toArray(String[]::new))
                    .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TcAiCodePort.class));
        }
    }

    @Test
    void unusableTokenStopsStartupWithoutShowingIt() throws IOException {
        Path token = Files.writeString(folder.resolve("token"), "fake broken");
        runner.withPropertyValues("nori.ai.integration.enabled=true", BASE_URL + "http://gitlab.test/api/v4", "tc.ui.ai.gitlab.token-file=" + token,
                "tc.ui.ai.gitlab.projects[0].project-id=28", "tc.ui.ai.gitlab.projects[0].repository=repo-a").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasStackTraceContaining("tc.ui.ai.gitlab.token-file")
                    .satisfies(failure -> assertThat(failure.toString()).doesNotContain("fake broken"));
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"tc.ui.ai.gitlab.request-timeout-ms=0"})
    void nonPositiveLimitsStopStartup(String property) {
        runner.withPropertyValues(property).run(context -> assertThat(context).hasFailed());
    }
}
