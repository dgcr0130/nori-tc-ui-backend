package com.nori.tc.ui.adapters.tempo;

/** 한 번의 조회가 실패한 이유입니다. 메시지에 원천 본문이나 질의를 담지 않습니다. */
final class TempoReadException extends RuntimeException {
    enum Kind { DEADLINE, NOT_FOUND, SOURCE }

    private final Kind kind;

    TempoReadException(final Kind kind, final String message, final Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    static TempoReadException malformed(final String message, final Throwable cause) {
        return new TempoReadException(Kind.SOURCE, "응답 형식 오류: " + message, cause);
    }

    Kind kind() {
        return kind;
    }
}
