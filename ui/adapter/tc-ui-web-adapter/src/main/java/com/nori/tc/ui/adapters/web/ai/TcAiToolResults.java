package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;

/** 도구 처리기가 함께 쓰는 결과 조립입니다. */
final class TcAiToolResults {
    private static final String APPROVED_TEXT = "승인된 업무 자료";
    /** 원천에서 일부만 받았음을 알리는 누락 사유입니다. 값을 가린 {@link TcAiToolRegistrar#PROJECTION_REASON}과 구분합니다. */
    private static final String SOURCE_PARTIAL_REASON = "sourcePartial";

    private TcAiToolResults() {}

    static AiToolResult of(final AiToolResult.Status status, final List<AiToolItem> items, final List<String> missing) {
        return new AiToolResult(status, items, missing, List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
    }

    static AiToolResult invalidInput() {
        return of(AiToolResult.Status.FAILED, List.of(), List.of());
    }

    static AiToolResult unavailable() {
        return of(AiToolResult.Status.SOURCE_UNAVAILABLE, List.of(), List.of());
    }

    /** 값이 null인 키는 투영에서 빠집니다. */
    static AiToolItem item(final String ref, final Map<String, Object> values, final Instant time) {
        return new AiToolItem(ref, APPROVED_TEXT, values, time);
    }

    /** 요청 구간 전체를 빠짐없이 셌을 때 결과 맨 앞에 두는 요약 항목입니다. */
    static AiToolItem summary(final long count, final Instant first, final Instant last) {
        return item("summary", Map.of("total", Map.of("count", count, "firstAt", first.toString(), "lastAt", last.toString())), null);
    }

    static AiToolResult beforeDeadline(final AiToolCall call, final AiToolResult result) {
        if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(call.deadline())) {
            return of(AiToolResult.Status.TIMEOUT, List.of(), List.of());
        }
        return result;
    }

    /** 원천이 설정되지 않아 포트가 없으면 읽지 않고 원천 이용 불가로 답합니다. */
    static <P, T extends TcAiSourceItem> AiToolResult fromSource(final AiToolCall call, final ObjectProvider<P> source,
            final Function<P, TcAiSourceResult<T>> read, final Function<T, AiToolItem> item) {
        P port = source.getIfAvailable();
        if (port == null) return unavailable();
        var facts = read.apply(port);
        var items = new ArrayList<AiToolItem>();
        if (facts.total() != null) {
            items.add(summary(facts.total().count(), facts.total().first(), facts.total().last()));
        }
        facts.items().stream().map(item).forEach(items::add);
        var ranges = facts.missingRanges().stream()
                .map(range -> new AiToolResult.TimeRange(range.from(), range.to())).toList();
        return beforeDeadline(call, new AiToolResult(AiToolResult.Status.valueOf(facts.status().name()),
                items, facts.missingReasons(), List.of(),
                new AiToolResult.RetentionMeta(ranges, List.of())));
    }

    /** 원천별 누락 사유를 밖에 알리지 않는 기존 도구의 결과입니다. 일부만 읽었다는 사실은 남깁니다. */
    static AiToolResult withoutReasons(final AiToolResult result) {
        var missing = result.status() == AiToolResult.Status.PARTIAL
                ? List.of(SOURCE_PARTIAL_REASON) : List.<String>of();
        return new AiToolResult(result.status(), result.items(), missing, result.warnings(), result.retentionMeta());
    }
}
