package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;
import java.util.SequencedSet;

/**
 * 서비스 로그를 읽는 경계입니다. 기간은 시작을 포함하고 끝을 포함하지 않으며, 항목은 최신순입니다.
 * 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다.
 */
public interface TcAiLogPort {
    /** 주어진 서비스들의 오류 로그를 합친 결과입니다. 구간 전체를 셌으면 총계를 담습니다. */
    TcAiSourceResult<Entry> errors(SequencedSet<String> services, Instant from, Instant to, Instant deadline);

    /** 주어진 서비스들의 모든 레벨 로그를 합친 결과입니다. */
    TcAiSourceResult<Entry> service(SequencedSet<String> services, Instant from, Instant to, Instant deadline);

    /** 한 설비에 관한 모든 서비스의 로그입니다. */
    TcAiSourceResult<Entry> equipment(String eqpId, Instant from, Instant to, Instant deadline);

    /** service는 실제 서비스 이름입니다. 원천에 없는 값은 null입니다. message는 가리지 않은 원문이며 투영이 가립니다. */
    record Entry(String ref, Instant time, String service, String level, String logger, String eventCode,
                 String exceptionType, String traceId, String message) implements TcAiSourceItem {
        public Entry {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(time, "로그 시각은 필수입니다.");
        }
    }
}
