package com.nori.tc.ui.adapters.gitlab;

/** 소스 저장소를 읽지 못한 이유입니다. 메시지에 원천 본문이나 토큰을 담지 않습니다. */
final class GitlabReadException extends RuntimeException {
    private final boolean deadline;

    GitlabReadException(final boolean deadline, final String message, final Throwable cause) {
        super(message, cause);
        this.deadline = deadline;
    }

    /** 원천 장애가 아니라 전체 기한이 지나서 멈췄는지입니다. */
    boolean deadline() {
        return deadline;
    }
}
