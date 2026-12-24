package com.nori.tc.ui.adapters.gitlab.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 소스 저장소 연결 설정입니다. 주소·토큰 파일·프로젝트 가운데 하나라도 없으면 코드 원천을 쓰지 않습니다.
 *
 * @param baseUrl 소스 저장소 주소
 * @param tokenFile 읽기 토큰이 든 파일 경로
 * @param projects 검색할 프로젝트
 * @param requestTimeoutMs 요청 한 건의 제한 시간(밀리초)
 */
@ConfigurationProperties(prefix = "tc.ui.ai.gitlab")
public record UiGitlabProperties(@DefaultValue("") String baseUrl, @DefaultValue("") String tokenFile,
                                 @DefaultValue List<Project> projects, @DefaultValue("5000") long requestTimeoutMs) {
    public UiGitlabProperties {
        projects = List.copyOf(projects);
        if (requestTimeoutMs <= 0) {
            throw new IllegalArgumentException("tc.ui.ai.gitlab.request-timeout-ms 는 양수여야 합니다. 값=" + requestTimeoutMs);
        }
    }

    /**
     * @param repository 답변에 쓰는 저장소 이름
     * @param projectId 소스 저장소의 프로젝트 ID
     * @param ref 검색할 브랜치
     */
    public record Project(String repository, String projectId, @DefaultValue("main") String ref) {}
}
