package com.nori.tc.ui.adapters.gitlab;

/**
 * 검색할 프로젝트입니다.
 *
 * @param repository 답변과 항목 참조에 쓰는 저장소 이름
 * @param projectId 소스 저장소의 프로젝트 ID
 * @param ref 검색할 브랜치
 */
public record GitlabProject(String repository, String projectId, String ref) {
    public GitlabProject {
        if (repository == null || !repository.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new IllegalArgumentException("tc.ui.ai.gitlab.projects[].repository 는 영문·숫자·._- 1~100자여야 합니다. 값=" + repository);
        }
        if (projectId == null || projectId.isBlank() || ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("tc.ui.ai.gitlab.projects[] 에는 project-id 와 ref 가 있어야 합니다. repository=" + repository);
        }
    }
}
