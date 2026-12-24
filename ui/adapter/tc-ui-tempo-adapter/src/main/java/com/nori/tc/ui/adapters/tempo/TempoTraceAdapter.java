package com.nori.tc.ui.adapters.tempo;

import com.nori.tc.ui.adapters.tempo.TempoReadException.Kind;
import com.nori.tc.ui.adapters.tempo.TempoTraceFormat.Hit;
import com.nori.tc.ui.adapters.tempo.TempoTraceFormat.RawSpan;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiTracePort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SequencedSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 분산 추적을 추적 저장소(Tempo)에서 읽습니다. */
public final class TempoTraceAdapter implements TcAiTracePort, AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(TempoTraceAdapter.class);
    private static final int SPAN_LIMIT = 100;
    private static final int TRACE_LIMIT = 50;
    private static final int SEARCH_LIMIT = 500;
    /** 추적의 상태를 정하려고 함께 받는 구간 수입니다. */
    private static final int STATUS_SPANS = 20;
    /** 읽은 것을 돌려줄 시간입니다. 기한을 넘겨 돌려준 결과는 호출자가 버립니다. */
    private static final Duration RETURN_MARGIN = Duration.ofMillis(500);

    private final TempoClient client;
    private final Duration retention;
    private final Clock clock;

    public TempoTraceAdapter(final String baseUrl, final Duration retention, final Duration requestTimeout, final Clock clock) {
        this.client = new TempoClient(baseUrl, requestTimeout, clock);
        this.retention = retention;
        this.clock = clock;
    }

    @Override
    public TcAiSourceResult<Span> read(final String traceId, final Instant deadline) {
        String id = TempoTraceFormat.traceId(traceId);
        final TempoTraceFormat.Trace trace;
        try {
            trace = TempoTraceFormat.trace(client.trace(id, stop(deadline)), TcAiPublicTool.SERVICES);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return empty(Status.TIMEOUT);
        } catch (TempoReadException failure) {
            // 보관 기간이 지나 지워진 것과 처음부터 없던 것을 구분할 수 없으므로 0건으로 확정하지 않습니다.
            if (failure.kind() == Kind.NOT_FOUND) return partial(List.of(), List.of("traceNotFound"), List.of());
            logFailure("trace", failure);
            return empty(failure.kind() == Kind.DEADLINE ? Status.TIMEOUT : Status.SOURCE_UNAVAILABLE);
        }
        var reasons = new ArrayList<String>();
        if (trace.foreign()) reasons.add("foreignServices");
        else if (trace.spans().isEmpty()) reasons.add("traceNotFound");
        if (trace.spans().size() > SPAN_LIMIT) reasons.add(TcAiSourceResult.ITEM_LIMIT);
        var spans = spans(id, trace.spans());
        return reasons.isEmpty() ? new TcAiSourceResult<>(Status.SUCCESS, spans, List.of(), List.of()) : partial(spans, reasons, List.of());
    }

    @Override
    public TcAiSourceResult<Summary> search(final SequencedSet<String> services, final Instant from, final Instant to,
                                            final Instant deadline) {
        if (services.isEmpty() || !TcAiPublicTool.SERVICES.containsAll(services)) {
            throw new IllegalArgumentException("허용하지 않은 서비스입니다.");
        }
        Instant now = clock.instant();
        Instant end = to.isAfter(now) ? now : to;
        if (!from.isBefore(end)) return empty(Status.EMPTY);
        Instant oldest = now.minus(retention);
        if (!end.isAfter(oldest)) {
            return new TcAiSourceResult<>(Status.OUT_OF_RETENTION, List.of(), List.of(), List.of(new Range(from, end)));
        }
        var window = new Range(from.isBefore(oldest) ? oldest : from, end);
        Instant stop = stop(deadline);
        // 뿌리 서비스 이름은 추적 단위 조건이라 다른 서비스에서 난 오류도 함께 찾습니다.
        String roots = "rootServiceName =~ \"" + String.join("|", services) + "\"";
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 주기 작업과 헬스 확인은 수가 많아 검색 상한을 다 차지하므로 요청·메시지를 주고받은 종류만 찾습니다. 오류가 난 것은 첫 검색에 나옵니다.
            var searches = pool.invokeAll(List.<Callable<Found>>of(
                    () -> find("{ " + roots + " && status = error }", 1, services, window, stop),
                    () -> find("{ " + roots + " && (kind = server || kind = consumer || kind = producer)"
                            + " && rootName !~ \"(?i).*health.*\" } | select(status)", STATUS_SPANS, services, window, stop)));
            return merged(outcome(searches.getFirst()), outcome(searches.getLast()), window,
                    from.isBefore(oldest) ? new Range(from, oldest) : null);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return empty(Status.TIMEOUT);
        }
    }

    @Override
    public void close() {
        client.close();
    }

    /**
     * 검색 한 번의 결과입니다.
     *
     * @param limited 상한에 걸려 빠진 추적이 있을 수 있는지
     * @param failure 실패하지 않았으면 null
     */
    private record Found(List<Hit> hits, boolean limited, Kind failure) {
        private boolean complete() { return !limited && failure == null; }
    }

    private Found find(final String query, final int spans, final Set<String> services, final Range window, final Instant stop)
            throws InterruptedException {
        try {
            long endSecond = window.to().getEpochSecond() + (window.to().getNano() == 0 ? 0 : 1);
            var hits = TempoTraceFormat.hits(client.search(query, window.from().getEpochSecond(), endSecond, SEARCH_LIMIT, spans, stop));
            // 저장소는 초 단위로, 기간에 걸치기만 한 추적도 주므로 시작 시각으로 다시 거릅니다.
            return new Found(hits.stream().filter(hit -> hit.service() != null && services.contains(hit.service())
                    && !hit.startedAt().isBefore(window.from()) && hit.startedAt().isBefore(window.to())).toList(),
                    hits.size() >= SEARCH_LIMIT, null);
        } catch (TempoReadException failure) {
            logFailure("search", failure);
            return new Found(List.of(), false, failure.kind());
        }
    }

    private static Found outcome(final Future<Found> search) throws InterruptedException {
        try { return search.get(); }
        catch (ExecutionException failed) {
            throw new IllegalStateException("추적을 검색하는 중 오류가 발생했습니다.", failed.getCause());
        }
    }

    private static TcAiSourceResult<Summary> merged(final Found failed, final Found every, final Range window, final Range expired) {
        if (failed.failure() != null && every.failure() != null) {
            return empty(failed.failure() == Kind.DEADLINE && every.failure() == Kind.DEADLINE ? Status.TIMEOUT : Status.SOURCE_UNAVAILABLE);
        }
        var traces = new LinkedHashMap<String, Summary>();
        for (var hit : failed.hits()) traces.put(hit.traceId(), summary(hit, "ERROR"));
        for (var hit : every.hits()) traces.putIfAbsent(hit.traceId(), summary(hit, status(hit, failed.complete())));
        var newestErrors = traces.values().stream().filter(trace -> "ERROR".equals(trace.status()))
                .sorted(Comparator.comparing(Summary::startedAt).reversed().thenComparing(Summary::traceId)).toList();
        var slowest = traces.values().stream().filter(trace -> !"ERROR".equals(trace.status()))
                .sorted(Comparator.comparing(Summary::durationMs).reversed()
                        .thenComparing(Comparator.comparing(Summary::startedAt).reversed()).thenComparing(Summary::traceId)).toList();
        var ordered = new ArrayList<>(newestErrors);
        ordered.addAll(slowest);

        var reasons = new LinkedHashSet<String>();
        var missing = new ArrayList<Range>();
        if (expired != null) {
            reasons.add("retention");
            missing.add(expired);
        }
        if (failed.failure() != null) reasons.add("errorSearch:" + cause(failed.failure()));
        if (every.failure() != null) reasons.add("slowSearch:" + cause(every.failure()));
        if (failed.limited() || every.limited()) reasons.add("searchLimit");
        // 검색이 주지 않은 추적은 시각을 알 수 없으므로 검색한 기간 전체를 누락으로 둡니다.
        if (!failed.complete() || !every.complete()) missing.add(window);
        var kept = ordered.subList(0, Math.min(TRACE_LIMIT, ordered.size()));
        if (kept.size() < ordered.size()) {
            reasons.add(TcAiSourceResult.ITEM_LIMIT);
            if (!missing.contains(window)) missing.add(span(ordered.subList(TRACE_LIMIT, ordered.size())));
        }
        if (!reasons.isEmpty()) return partial(kept, List.copyOf(reasons), missing);
        return new TcAiSourceResult<>(kept.isEmpty() ? Status.EMPTY : Status.SUCCESS, kept, List.of(), List.of());
    }

    private static Range span(final List<Summary> traces) {
        var starts = traces.stream().map(Summary::startedAt).sorted().toList();
        return new Range(starts.getFirst(), starts.getLast().plusNanos(1));
    }

    private static String cause(final Kind failure) {
        return failure == Kind.DEADLINE ? "deadline" : "source";
    }

    private static Summary summary(final Hit hit, final String status) {
        return new Summary("trace:" + hit.traceId(), hit.traceId(), hit.service(), hit.operation(), hit.startedAt(), hit.durationMs(), status);
    }

    /** 함께 받은 것은 요청·메시지 구간뿐이라, 오류 검색이 완전할 때만 다른 구간에도 오류가 없다고 봅니다. 확정할 수 없으면 null입니다. */
    private static String status(final Hit hit, final boolean errorsKnown) {
        if (hit.statuses().contains("error")) return "ERROR";
        if (!errorsKnown) return null;
        if (hit.statuses().contains("ok")) return "OK";
        return hit.everySpan() ? "UNSET" : null;
    }

    /** 상한을 넘으면 오류 구간, 뿌리 구간, 긴 구간 순으로 남깁니다. 결과는 시작 시각순입니다. */
    private static List<Span> spans(final String traceId, final List<RawSpan> spans) {
        var ids = spans.stream().map(RawSpan::spanId).collect(Collectors.toSet());
        var important = Comparator.comparingInt((RawSpan span) -> "ERROR".equals(span.status()) ? 0
                        : span.parentSpanId() == null || !ids.contains(span.parentSpanId()) ? 1 : 2)
                .thenComparing(Comparator.comparingLong(RawSpan::durationNanos).reversed());
        // 같은 시각이면 감싸는 쪽인 긴 구간이 먼저입니다. 나머지 기준은 다시 읽어도 순서를 같게 합니다.
        var chronological = Comparator.comparingLong(RawSpan::startNanos)
                .thenComparing(Comparator.comparingLong(RawSpan::durationNanos).reversed())
                .thenComparing(RawSpan::spanId).thenComparing(RawSpan::toString);
        var ordered = spans.stream().sorted(chronological).toList();
        // 호출한 쪽과 받은 쪽이 구간 ID를 함께 쓰는 추적이 있어, 겹치면 뒤엣것의 참조에 순번을 붙입니다.
        var refs = new LinkedHashMap<RawSpan, String>();
        Map<String, Integer> used = new HashMap<>();
        for (var span : ordered) {
            int count = used.merge(span.spanId(), 1, Integer::sum);
            refs.put(span, "span:" + traceId + ":" + span.spanId() + (count == 1 ? "" : ":" + count));
        }
        return ordered.stream().sorted(important).limit(SPAN_LIMIT).sorted(chronological)
                .map(span -> new Span(refs.get(span), span.spanId(), span.parentSpanId(), span.service(), span.operation(),
                        TempoTraceFormat.instant(span.startNanos()), span.durationNanos() / 1_000_000, span.status(), span.errorMessage()))
                .toList();
    }

    private Instant stop(final Instant deadline) {
        Duration tenth = Duration.between(clock.instant(), deadline).dividedBy(10);
        return deadline.minus(tenth.compareTo(RETURN_MARGIN) < 0 ? tenth : RETURN_MARGIN);
    }

    private static void logFailure(final String request, final TempoReadException failure) {
        if (failure.kind() == Kind.DEADLINE) return;
        log.warn("AI_TEMPO_READ_FAILED. request={}, reason={}, cause={}", request, failure.getMessage(),
                failure.getCause() == null ? null : failure.getCause().getClass().getName());
    }

    private static <T extends TcAiSourceItem> TcAiSourceResult<T> partial(final List<T> items, final List<String> reasons,
                                                                          final List<Range> missing) {
        return new TcAiSourceResult<>(Status.PARTIAL, items, reasons, missing);
    }

    private static <T extends TcAiSourceItem> TcAiSourceResult<T> empty(final Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }
}
