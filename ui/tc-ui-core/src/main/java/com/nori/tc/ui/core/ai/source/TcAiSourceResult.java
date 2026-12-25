package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * 원천 읽기 결과입니다. 상태와 내용이 어긋나면 만들 수 없습니다.
 *
 * <ul>
 *   <li>SUCCESS: 요청 범위를 전부 읽었고 1건 이상입니다.</li>
 *   <li>EMPTY: 요청 범위를 전부 읽었고 0건임이 확정됐습니다. 사유는 {@link #LINE_RANGE} 하나만 있을 수 있습니다.</li>
 *   <li>PARTIAL: 일부만 읽었습니다. 사유가 반드시 있고, 시각 범위면 읽지 못한 구간을 적습니다.</li>
 *   <li>OUT_OF_RETENTION: 요청 기간 전체가 보관 기간 밖입니다.</li>
 *   <li>SOURCE_UNAVAILABLE: 원천이 응답하지 않습니다. TIMEOUT: 기한 안에 끝내지 못했습니다.</li>
 * </ul>
 *
 * @param items 중요한 순서이며 시각 자료는 최신순입니다. 공통 외피는 앞의 100개만 남깁니다.
 * @param missingReasons 누락 사유입니다. 계약 필드 이름과 같은 사유를 적으면 브로커가 그 필드 값을 버립니다.
 * @param total 요청 구간 전체를 빠짐없이 센 총계이며, 세지 못했으면 null입니다.
 *              SUCCESS이거나 {@link #ITEM_LIMIT} 하나 때문에 PARTIAL일 때만 있을 수 있습니다.
 */
public record TcAiSourceResult<T extends TcAiSourceItem>(Status status, List<T> items, List<String> missingReasons,
                                                        List<Range> missingRanges, Total total) {
    /** 구간은 전부 확인했지만 항목 수 상한 때문에 오래된 항목을 뺐다는 사유입니다. */
    public static final String ITEM_LIMIT = "itemLimit";
    /** 파일은 끝까지 읽었지만 요청한 줄이 파일의 끝보다 뒤라는 사유입니다. */
    public static final String LINE_RANGE = "lineRange";
    /** 공통 외피 상한 99건에서 투영이 덧붙일 사유의 자리를 남긴 값입니다. */
    private static final int MAX_MISSING = 90;

    public enum Status { SUCCESS, EMPTY, PARTIAL, OUT_OF_RETENTION, SOURCE_UNAVAILABLE, TIMEOUT }

    /** 시작은 포함하고 끝은 포함하지 않습니다. */
    public record Range(Instant from, Instant to) {
        public Range {
            if (!from.isBefore(to)) throw new IllegalArgumentException("누락 구간의 시작은 끝보다 앞서야 합니다.");
        }
    }

    /** 요청 구간 전체의 건수와 처음·마지막 시각입니다. 0건은 총계 대신 EMPTY로 확정합니다. */
    public record Total(long count, Instant first, Instant last) {
        public Total {
            if (count < 1 || first.isAfter(last)) throw new IllegalArgumentException("원천 총계가 올바르지 않습니다.");
        }
    }

    /** 총계가 없는 결과입니다. */
    public TcAiSourceResult(Status status, List<T> items, List<String> missingReasons, List<Range> missingRanges) {
        this(status, items, missingReasons, missingRanges, null);
    }

    public TcAiSourceResult {
        Objects.requireNonNull(status, "원천 결과 상태는 필수입니다.");
        items = List.copyOf(items);
        missingReasons = List.copyOf(missingReasons);
        missingRanges = List.copyOf(missingRanges);
        boolean complete = missingReasons.isEmpty() && missingRanges.isEmpty();
        require(switch (status) {
            case SUCCESS -> !items.isEmpty() && complete;
            case EMPTY -> items.isEmpty() && (complete || missingReasons.equals(List.of(LINE_RANGE)) && missingRanges.isEmpty());
            case PARTIAL -> !missingReasons.isEmpty();
            case OUT_OF_RETENTION, SOURCE_UNAVAILABLE, TIMEOUT -> items.isEmpty();
        }, "원천 결과의 상태와 내용이 맞지 않습니다: " + status);
        require(total == null || status == Status.SUCCESS
                        || status == Status.PARTIAL && missingReasons.equals(List.of(ITEM_LIMIT)),
                "구간 전체를 확인하지 못한 결과에는 총계를 담을 수 없습니다.");
        require(total == null || total.count() >= items.size(), "원천 총계가 항목 수보다 작습니다.");
        require(missingReasons.size() <= MAX_MISSING && missingRanges.size() <= MAX_MISSING,
                "누락 사유와 누락 구간은 각각 " + MAX_MISSING + "건 이하여야 합니다.");
        require(missingReasons.stream().allMatch(reason -> !reason.isBlank() && reason.length() <= 128),
                "누락 사유는 1~128자여야 합니다.");
        var refs = new HashSet<String>();
        require(items.stream().allMatch(item -> refs.add(item.ref())), "원천 항목 참조가 한 결과 안에서 겹칩니다.");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
