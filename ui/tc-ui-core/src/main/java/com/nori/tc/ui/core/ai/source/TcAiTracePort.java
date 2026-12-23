package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;
import java.util.SequencedSet;

/** 분산 추적을 읽는 경계입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다. */
public interface TcAiTracePort {
    /** 추적 하나의 구간 목록입니다. */
    TcAiSourceResult<Span> read(String traceId, Instant deadline);

    /** 주어진 서비스들의 추적을 합친 목록입니다. 기간은 시작을 포함하고 끝을 포함하지 않으며, 항목은 중요한 순서입니다. */
    TcAiSourceResult<Summary> search(SequencedSet<String> services, Instant from, Instant to, Instant deadline);

    /** 원천에 없는 값은 null입니다. errorMessage는 가리지 않은 원문이며 투영이 가립니다. */
    record Span(String ref, String spanId, String parentSpanId, String service, String operation, Instant startedAt,
                Long durationMs, String status, String errorMessage) implements TcAiSourceItem {
        public Span {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(startedAt, "구간 시작 시각은 필수입니다.");
        }
    }

    /** 원천에 없는 값은 null입니다. */
    record Summary(String ref, String traceId, String service, String operation, Instant startedAt, Long durationMs,
                   String status) implements TcAiSourceItem {
        public Summary {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(startedAt, "추적 시작 시각은 필수입니다.");
        }
    }
}
