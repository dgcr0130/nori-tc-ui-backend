package com.nori.tc.ui.adapters.loki;

/** 한 번의 조회가 실패한 이유입니다. 메시지에 원천 본문이나 질의를 담지 않습니다. */
final class LokiReadException extends RuntimeException {
    enum Kind { DEADLINE, TOO_LARGE, SOURCE }

    private final Kind kind;

    LokiReadException(final Kind kind, final String message, final Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    Kind kind() {
        return kind;
    }
}
