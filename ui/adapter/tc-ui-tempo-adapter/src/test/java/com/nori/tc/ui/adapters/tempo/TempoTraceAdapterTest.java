package com.nori.tc.ui.adapters.tempo;

import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiTracePort.Span;
import com.nori.tc.ui.core.ai.source.TcAiTracePort.Summary;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class TempoTraceAdapterTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Instant NOW = Instant.parse("2026-12-24T03:00:00Z");
    private static final Instant FROM = NOW.minus(Duration.ofHours(2));
    private static final Instant AT = NOW.minus(Duration.ofHours(1));
    private static final String TRACE = "0193dd9773c35da60429c2351bec9912";
    private static final String BACKEND = "tc-ui-backend";
    private static final String GATEWAY = "tc-gateway";

    private final Clock clock = Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), NOW));
    private FakeTempo tempo;
    private TempoTraceAdapter traces;

    @BeforeEach
    void start() throws IOException {
        tempo = new FakeTempo();
        traces = adapter(Duration.ofSeconds(20));
    }

    @AfterEach
    void stop() {
        traces.close();
        tempo.close();
    }

    @Test
    void traceBecomesSpansInStartOrder() {
        var failed = span(id(2), id(1), "SELECT tc_eqp", 1_500_000, 2_999_999);
        failed.put("status", Map.of("code", "STATUS_CODE_ERROR", "message", "연결 끊김"));
        failed.put("events", List.of(Map.of("name", "retry"), Map.of("name", "exception", "attributes", List.of(
                attribute("exception.type", "java.net.SocketException"), attribute("exception.message", "Connection reset"),
                attribute("exception.stacktrace", "at com.nori.Secret")))));
        var root = span(id(1), null, "GET /api/eqps", 0, 5_000_000);
        root.put("status", Map.of("code", "STATUS_CODE_OK"));
        store(batch(GATEWAY, failed), batch(BACKEND, root, span(id(3), id(1), "render", 4_000_000, 100)));

        var result = read();

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new Span("span:" + TRACE + ":" + id(1), id(1), null, BACKEND, "GET /api/eqps", AT, 5L, "OK", null),
                new Span("span:" + TRACE + ":" + id(2), id(2), id(1), GATEWAY, "SELECT tc_eqp", AT.plusNanos(1_500_000), 2L, "ERROR",
                        "연결 끊김\njava.net.SocketException: Connection reset"),
                new Span("span:" + TRACE + ":" + id(3), id(3), id(1), BACKEND, "render", AT.plusNanos(4_000_000), 0L, "UNSET", null)),
                result.items());
    }

    @Test
    void base64SpanIdsBecomeHex() {
        store(batch(BACKEND, span(base64("00f067aa0ba902b7"), base64("fbff000000000001"), "GET", 0, 1)));
        var span = read().items().getFirst();
        assertEquals(List.of("00f067aa0ba902b7", "fbff000000000001"), List.of(span.spanId(), span.parentSpanId()));
    }

    @Test
    void shortTraceIdIsPaddedBeforeReading() {
        store(batch(BACKEND, span(id(1), null, "GET", 0, 1)));
        assertEquals(read().items(), traces.read(TRACE.substring(1), deadline()).items());
        assertEquals(List.of("/api/traces/" + TRACE + " ", "/api/traces/" + TRACE + " "), tempo.requests);
    }

    @Test
    void spansOfOtherSystemsAreDroppedAndReported() {
        store(batch("ads", span(id(1), null, "남의 요청", 0, 9)), batch(BACKEND, span(id(2), id(1), "GET", 1, 1)), batch(null, span(id(3), id(2), "이름 없음", 2, 1)));
        var mixed = read();
        assertEquals(Status.PARTIAL, mixed.status());
        assertEquals(List.of("foreignServices"), mixed.missingReasons());
        assertEquals(List.of(BACKEND), mixed.items().stream().map(Span::service).toList());

        store(batch("wsm", span(id(1), null, "남의 요청", 0, 9)));
        var foreign = read();
        assertEquals(new TcAiSourceResult<Span>(Status.PARTIAL, List.of(), List.of("foreignServices"), List.of()), foreign);
    }

    @Test
    void unknownTraceIsNotConfirmedAsNothing() {
        assertEquals(new TcAiSourceResult<Span>(Status.PARTIAL, List.of(), List.of("traceNotFound"), List.of()), read());
    }

    @Test
    @SuppressWarnings("unchecked")
    void crowdedTraceKeepsErrorsThenRootsThenTheLongest() {
        var spans = IntStream.range(0, 120).mapToObj(i -> span(id(i + 10), id(1), "child", 1_000 + i, 1_000 + i)).toList();
        spans.getFirst().put("status", Map.of("code", "STATUS_CODE_ERROR"));
        store(batch(BACKEND, Stream.concat(spans.stream(), Stream.of(span(id(1), null, "root", 0, 1))).toList().toArray(Map[]::new)));

        var result = read();

        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of(TcAiSourceResult.ITEM_LIMIT), result.missingReasons());
        var expected = IntStream.concat(IntStream.of(1, 10), IntStream.range(32, 130)).mapToObj(TempoTraceAdapterTest::id).toList();
        assertEquals(expected, result.items().stream().map(Span::spanId).toList());
    }

    @Test
    void callerAndCalleeSharingASpanIdKeepSeparateStableRefs() {
        store(batch(GATEWAY, span(id(1), null, "call", 0, 9)), batch(BACKEND, span(id(1), null, "handle", 1, 5)));
        var refs = read().items().stream().map(Span::ref).toList();
        assertEquals(List.of("span:" + TRACE + ":" + id(1), "span:" + TRACE + ":" + id(1) + ":2"), refs);
        store(batch(BACKEND, span(id(1), null, "handle", 1, 5)), batch(GATEWAY, span(id(1), null, "call", 0, 9)));
        assertEquals(refs, read().items().stream().map(Span::ref).toList());
    }

    @Test
    void searchPutsNewestErrorsBeforeTheSlowest() {
        add(1, BACKEND, "GET", 0, 30, "unset");
        add(2, BACKEND, "POST", 1, 0, "unset", "error");
        add(3, BACKEND, "GET", 2, 900, "ok", "unset");
        add(4, BACKEND, "GET", 3, 5, "error");
        add(5, GATEWAY, "GET", 4, 5_000, "error");
        add(6, "ads", "GET", 5, 5_000, "error");

        var result = search(BACKEND);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(
                new Summary("trace:" + trace(4), trace(4), BACKEND, "GET", AT.plusSeconds(3), 5L, "ERROR"),
                new Summary("trace:" + trace(2), trace(2), BACKEND, "POST", AT.plusSeconds(1), 0L, "ERROR"),
                new Summary("trace:" + trace(3), trace(3), BACKEND, "GET", AT.plusSeconds(2), 900L, "OK"),
                new Summary("trace:" + trace(1), trace(1), BACKEND, "GET", AT, 30L, "UNSET")), result.items());
        assertEquals(List.of(5, 4, 2, 3, 1), numbers(traces.search(TcAiPublicTool.services(TcAiPublicTool.ALL), FROM, NOW, deadline())));
    }

    @Test
    void healthChecksAppearOnlyWhenTheyFail() {
        add(1, BACKEND, "GET /actuator/health", 0, 3, "unset");
        add(2, BACKEND, "http get /actuator/Health/liveness", 1, 3, "error");
        assertEquals(List.of(2), numbers(search(BACKEND)));
    }

    @Test
    void periodWithOnlyInternalWorkIsEmpty() {
        for (int i = 1; i <= 600; i++) add(i, BACKEND, "DemoRunConnectionReaper.reapTerminatedRuns", i, 5_000, "internal:unset", "client:ok");
        assertEquals(new TcAiSourceResult<Summary>(Status.EMPTY, List.of(), List.of(), List.of()), search(BACKEND));
    }

    @Test
    void onlyRequestsAndMessagesCompeteForTheSlowest() {
        for (int i = 1; i <= 600; i++) add(i, GATEWAY, "EVALSHA", i, 5_000, "client:unset");
        add(601, GATEWAY, "GET /api/line", 1, 30, "server:unset", "client:unset");
        add(602, GATEWAY, "eqp.event process", 2, 20, "consumer:unset", "internal:unset");
        add(603, GATEWAY, "eqp.event send", 3, 40, "producer:unset");
        add(604, GATEWAY, "RunHeartbeatScheduler.heartbeat", 4, 1, "internal:error");

        var result = search(GATEWAY);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(604, 603, 601, 602), numbers(result));
        assertEquals(List.of("ERROR", "UNSET", "UNSET", "UNSET"), result.items().stream().map(Summary::status).toList());
    }

    @Test
    void statusStaysUnknownUnlessEveryRequestSpanWasSeen() {
        add(1, BACKEND, "GET", 0, 3, Collections.nCopies(30, "unset").toArray(String[]::new));
        assertNull(search(BACKEND).items().getFirst().status());
    }

    @Test
    void nothingFoundIsEmptyEvenForAServiceWithoutTraces() {
        assertEquals(new TcAiSourceResult<Summary>(Status.EMPTY, List.of(), List.of(), List.of()), search("tc-ui-front"));
    }

    @Test
    void searchLimitMeansSomeTracesMayBeMissing() {
        for (int i = 1; i <= 499; i++) add(i, BACKEND, "GET", i, i, "unset");
        var whole = search(BACKEND);
        assertEquals(List.of(TcAiSourceResult.ITEM_LIMIT), whole.missingReasons());
        assertEquals(IntStream.range(0, 50).mapToObj(i -> 499 - i).toList(), numbers(whole));
        assertEquals(List.of(new Range(AT.plusSeconds(1), AT.plusSeconds(449).plusNanos(1))), whole.missingRanges());

        add(500, BACKEND, "GET", 500, 500, "unset");
        var limited = search(BACKEND);
        assertEquals(Status.PARTIAL, limited.status());
        assertEquals(List.of("searchLimit", TcAiSourceResult.ITEM_LIMIT), limited.missingReasons());
        assertEquals(1, limited.missingRanges().size());
        assertEquals(FROM, limited.missingRanges().getFirst().from());
    }

    @Test
    void onlyTracesStartedInsideThePeriodCount() {
        var from = AT.plusMillis(500);
        tempo.traces.add(new FakeTempo.Stored(trace(1), BACKEND, "GET", nanos(from) - 1, 5_000, spans("server:unset")));
        tempo.traces.add(new FakeTempo.Stored(trace(2), BACKEND, "GET", nanos(from), 1, spans("server:unset")));
        tempo.traces.add(new FakeTempo.Stored(trace(3), BACKEND, "GET", nanos(from.plusSeconds(1)), 1, spans("server:unset")));
        assertEquals(List.of(2), numbers(traces.search(TcAiPublicTool.services(BACKEND), from, from.plusSeconds(1), deadline())));
    }

    @Test
    void periodIsCutToTheRetentionAndToNow() {
        add(1, BACKEND, "GET", 0, 3, "unset");
        var services = TcAiPublicTool.services(BACKEND);
        var old = NOW.minus(Duration.ofDays(3));

        var partly = traces.search(services, old, NOW.plus(Duration.ofDays(1)), deadline());
        assertEquals(Status.PARTIAL, partly.status());
        assertEquals(List.of("retention"), partly.missingReasons());
        assertEquals(List.of(1), numbers(partly));
        assertEquals(1, partly.missingRanges().size());
        assertEquals(old, partly.missingRanges().getFirst().from());
        var cut = Duration.between(NOW.minus(Duration.ofHours(24)), partly.missingRanges().getFirst().to());
        assertTrue(!cut.isNegative() && cut.compareTo(Duration.ofMinutes(1)) < 0, "보관 경계는 지금부터 24시간 전입니다. 차이=" + cut);

        tempo.requests.clear();
        var outside = traces.search(services, old, old.plusSeconds(60), deadline());
        assertEquals(new TcAiSourceResult<Summary>(Status.OUT_OF_RETENTION, List.of(), List.of(), List.of(new Range(old, old.plusSeconds(60)))), outside);
        assertEquals(Status.EMPTY, traces.search(services, NOW.plus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(2)), deadline()).status());
        assertEquals(List.of(), tempo.requests);
    }

    @Test
    void oneFailedSearchLeavesTheOtherAsPartial() {
        add(1, BACKEND, "GET", 0, 3, "ok");
        add(2, BACKEND, "GET", 1, 9, "unset", "error");
        add(3, BACKEND, "GET", 2, 5, "unset", "client:error");
        tempo.fail(request -> request.contains("status = error"), FakeTempo.body(503, "바쁨"));
        var withoutErrors = search(BACKEND);
        assertEquals(Status.PARTIAL, withoutErrors.status());
        assertEquals(List.of("errorSearch:source"), withoutErrors.missingReasons());
        assertEquals(1, withoutErrors.missingRanges().size());
        // 요청 구간에 오류가 없어도 받지 못한 다른 구간에는 있을 수 있어 상태를 정하지 않습니다.
        assertEquals(List.of(2, 3, 1), numbers(withoutErrors));
        assertEquals(Arrays.asList("ERROR", null, null), withoutErrors.items().stream().map(Summary::status).toList());
    }

    static Stream<Arguments> brokenAnswers() {
        return Stream.of(
                Arguments.of("5xx", FakeTempo.body(500, "fake-secret")),
                Arguments.of("깨진 JSON", FakeTempo.body(200, "{\"batches\":[")),
                Arguments.of("목록 없음", FakeTempo.body(200, "{}")),
                Arguments.of("크기 초과", FakeTempo.body(200, " ".repeat(TempoClient.MAX_BODY_BYTES + 1))),
                Arguments.of("끊긴 연결", (FakeTempo.Answer) exchange -> exchange.sendResponseHeaders(200, 100)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("brokenAnswers")
    void brokenSourceIsUnavailable(String name, FakeTempo.Answer answer) {
        tempo.fail(request -> true, answer);
        assertEquals(new TcAiSourceResult<Span>(Status.SOURCE_UNAVAILABLE, List.of(), List.of(), List.of()), read());
        assertEquals(new TcAiSourceResult<Summary>(Status.SOURCE_UNAVAILABLE, List.of(), List.of(), List.of()), search(BACKEND));
    }

    @Test
    void unreachableSourceIsUnavailable() {
        tempo.close();
        assertEquals(Status.SOURCE_UNAVAILABLE, read().status());
        assertEquals(Status.SOURCE_UNAVAILABLE, search(BACKEND).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"spanId", "startTimeUnixNano", "status"})
    void malformedSpanIsNotReadAsSomethingElse(String field) {
        var span = span(id(1), null, "GET", 0, 1);
        span.put(field, field.equals("status") ? Map.of("code", "STATUS_CODE_NEW") : "!");
        store(batch(BACKEND, span));
        assertEquals(Status.SOURCE_UNAVAILABLE, read().status());
    }

    @Test
    void slowSourceIsATimeoutAtTheDeadlineAndUnavailableBeforeIt() {
        tempo.fail(request -> true, exchange -> {
            // 헤더만 먼저 보내고 본문을 늦춥니다.
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().flush();
            Thread.sleep(10_000);
        });
        var deadline = clock.instant().plusSeconds(1);
        assertEquals(Status.TIMEOUT, traces.read(TRACE, deadline).status());
        assertTrue(clock.instant().isBefore(deadline), "기한 전에 돌려줘야 합니다.");
        assertEquals(Status.TIMEOUT, traces.search(TcAiPublicTool.services(BACKEND), FROM, NOW, clock.instant().plusSeconds(1)).status());
        assertEquals(Status.TIMEOUT, traces.read(TRACE, clock.instant()).status());
        try (var impatient = adapter(Duration.ofMillis(100))) {
            assertEquals(Status.SOURCE_UNAVAILABLE, impatient.read(TRACE, deadline()).status());
            assertEquals(Status.SOURCE_UNAVAILABLE, impatient.search(TcAiPublicTool.services(BACKEND), FROM, NOW, deadline()).status());
        }
    }

    @Test
    void cancelledCallStopsWithoutWaiting() {
        Thread.currentThread().interrupt();
        assertEquals(Status.TIMEOUT, search(BACKEND).status());
        assertTrue(Thread.interrupted());
        Thread.currentThread().interrupt();
        assertEquals(Status.TIMEOUT, read().status());
        assertTrue(Thread.interrupted());
    }

    @Test
    void inputsOutsideTheContractNeverReachTheSource() {
        assertThrows(IllegalArgumentException.class, () -> traces.read("../search", deadline()));
        assertThrows(IllegalArgumentException.class,
                () -> traces.search(new LinkedHashSet<>(List.of("ads")), FROM, NOW, deadline()));
        assertEquals(List.of(), tempo.requests);
    }

    private TempoTraceAdapter adapter(Duration requestTimeout) {
        return new TempoTraceAdapter(tempo.url() + "/", Duration.ofHours(24), requestTimeout, clock);
    }

    private Instant deadline() {
        return clock.instant().plusSeconds(20);
    }

    private TcAiSourceResult<Span> read() {
        return traces.read(TRACE, deadline());
    }

    private TcAiSourceResult<Summary> search(String service) {
        return traces.search(TcAiPublicTool.services(service), FROM, NOW, deadline());
    }

    /** 구간은 "종류:상태"이며, 종류가 없으면 요청을 받은 구간입니다. */
    private void add(int number, String service, String name, int second, long durationMs, String... spans) {
        tempo.traces.add(new FakeTempo.Stored(trace(number), service, name, nanos(AT.plusSeconds(second)), durationMs, spans(spans)));
    }

    private static List<FakeTempo.StoredSpan> spans(String... spans) {
        return Arrays.stream(spans).map(span -> span.contains(":") ? span : "server:" + span).map(span -> span.split(":"))
                .map(parts -> new FakeTempo.StoredSpan(parts[0], parts[1])).toList();
    }

    @SafeVarargs
    private void store(Map<String, Object>... batches) {
        tempo.bodies.put(TRACE, JSON.writeValueAsString(Map.of("batches", List.of(batches))));
    }

    @SafeVarargs
    private static Map<String, Object> batch(String service, Map<String, Object>... spans) {
        var attributes = service == null ? List.of() : List.of(attribute("host.name", "node01"), attribute("service.name", service));
        return Map.of("resource", Map.of("attributes", attributes), "scopeSpans", List.of(Map.of("spans", Arrays.asList(spans))));
    }

    private static Map<String, Object> span(String id, String parent, String name, long offsetNanos, long durationNanos) {
        var span = new LinkedHashMap<String, Object>();
        span.put("spanId", id);
        if (parent != null) span.put("parentSpanId", parent);
        span.put("name", name);
        span.put("startTimeUnixNano", Long.toString(nanos(AT) + offsetNanos));
        span.put("endTimeUnixNano", Long.toString(nanos(AT) + offsetNanos + durationNanos));
        span.put("status", Map.of());
        return span;
    }

    private static Map<String, Object> attribute(String key, String value) {
        return Map.of("key", key, "value", Map.of("stringValue", value));
    }

    private static List<Integer> numbers(TcAiSourceResult<Summary> result) {
        return result.items().stream().map(trace -> Integer.parseInt(trace.traceId(), 16)).toList();
    }

    private static String trace(int number) { return "%032x".formatted(number); }

    private static String id(int number) { return "%016x".formatted(number); }

    private static String base64(String hex) { return Base64.getEncoder().encodeToString(HexFormat.of().parseHex(hex)); }

    private static long nanos(Instant instant) { return instant.getEpochSecond() * 1_000_000_000L + instant.getNano(); }
}
