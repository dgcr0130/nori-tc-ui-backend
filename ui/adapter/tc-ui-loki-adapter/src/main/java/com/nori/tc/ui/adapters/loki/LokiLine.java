package com.nori.tc.ui.adapters.loki;

import java.time.Instant;

/**
 * 로그 저장소의 한 줄입니다. 세 값이 모두 같으면 같은 줄입니다.
 *
 * @param nanos 저장소가 준 시각(epoch 나노초)
 * @param text 줄 끝 개행을 뺀 원문
 */
record LokiLine(long nanos, String pod, String text) {
    static final long NANOS = 1_000_000_000L;

    Instant time() {
        return instant(nanos);
    }

    static Instant instant(final long nanos) {
        return Instant.ofEpochSecond(Math.floorDiv(nanos, NANOS), Math.floorMod(nanos, NANOS));
    }

    static long nanos(final Instant time) {
        return Math.addExact(Math.multiplyExact(time.getEpochSecond(), NANOS), time.getNano());
    }
}
