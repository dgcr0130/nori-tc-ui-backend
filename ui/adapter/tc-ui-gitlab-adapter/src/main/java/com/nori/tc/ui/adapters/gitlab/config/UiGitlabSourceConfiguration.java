package com.nori.tc.ui.adapters.gitlab.config;

import com.nori.tc.ui.adapters.gitlab.GitlabCodeAdapter;
import com.nori.tc.ui.adapters.gitlab.GitlabProject;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 소스 코드 원천 포트를 등록합니다. AI 연동이 켜져 있고 주소·토큰 파일·프로젝트가 모두 있을 때만 켜집니다.
 * 등록하지 않으면 도구는 원천 이용 불가로 답합니다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
@ConditionalOnExpression("!'${tc.ui.ai.gitlab.base-url:}'.isBlank() && !'${tc.ui.ai.gitlab.token-file:}'.isBlank()"
        + " && !'${tc.ui.ai.gitlab.projects[0].project-id:}'.isBlank()")
public class UiGitlabSourceConfiguration {
    /** 연결은 컨텍스트가 닫힐 때 함께 닫힙니다. */
    @Bean(destroyMethod = "close")
    public GitlabCodeAdapter gitlabCodeAdapter(final UiGitlabProperties properties) {
        var projects = properties.projects().stream()
                .map(project -> new GitlabProject(project.repository(), project.projectId(), project.ref())).toList();
        return new GitlabCodeAdapter(properties.baseUrl(), properties.tokenFile(), projects,
                Duration.ofMillis(properties.requestTimeoutMs()), Clock.systemUTC());
    }
}
