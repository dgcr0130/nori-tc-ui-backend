package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.ai.source.TcAiLogPort.Entry;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.SequencedSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import static org.junit.jupiter.api.Assertions.*;

class LokiLogAdapterTest {
    private static final Instant NOW = Instant.parse("2026-12-24T03:00:00Z");
    private static final Instant FROM = NOW.minus(Duration.ofHours(2));
    private static final Instant AT = NOW.minus(Duration.ofHours(1));
    private static final String GATEWAY = "tc-gateway";
    private static final String FRONT = "tc-ui-front";

    private final Clock clock = Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), NOW));
    private FakeLoki loki;
    private LokiLogAdapter logs;

    @BeforeEach
    void start() throws IOException {
        loki = new FakeLoki();
        logs = adapter(Duration.ofSeconds(20));
    }

    @AfterEach
    void stop() {
        logs.close();
        loki.close();
    }

    @Test
    void errorCarriesItsOwnPodsExceptionLines() {
        loki.add(GATEWAY, "pod-a", at(0), "2026-12-23 19:36:08.613 [WARN ] [] GW_COORDINATION_DEREGISTER_FAILED. "
                + "sessionId=tc-gateway:f75d:8173 state=[A, B] [tc-gateway-app - GatewayCoordinationRuntime] [PROCESSED=SpringApplicationShutdownHook]");
        loki.add(GATEWAY, "pod-a", at(1), "com.nori.common.delivery.error.CoordinationUnavailableException: Redis coordination script execution failed");
        loki.add(GATEWAY, "pod-b", at(1), head("INFO ", "", "다른 pod의 줄"));
        for (int i = 0; i < 7; i++) loki.add(GATEWAY, "pod-a", at(2 + i), "\tat com.nori.common.Script" + i + ".run(Script.java:64)");
        loki.add(GATEWAY, "pod-b", at(5), "java.lang.IllegalStateException: 다른 pod의 예외");
        loki.add(GATEWAY, "pod-a", at(9), "\tat org.springframework.Foo.bar(Foo.java:1)");
        loki.add(GATEWAY, "pod-a", at(10), "Caused by: org.springframework.data.redis.RedisSystemException: Error in execution");
        loki.add(GATEWAY, "pod-a", at(11), "\t... 12 common frames omitted");
        loki.add(GATEWAY, "pod-a", at(12), "Caused by: io.lettuce.core.RedisCommandTimeoutException");

        var result = errors(GATEWAY);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(new Total(1, AT, AT), result.total());
        var entry = result.items().getFirst();
        assertEquals(List.of(AT, GATEWAY, "WARN", "GatewayCoordinationRuntime", "GW_COORDINATION_DEREGISTER_FAILED",
                        "io.lettuce.core.RedisCommandTimeoutException"),
                List.of(entry.time(), entry.service(), entry.level(), entry.logger(), entry.eventCode(), entry.exceptionType()));
        assertNull(entry.traceId());
        assertEquals("""
                GW_COORDINATION_DEREGISTER_FAILED. sessionId=tc-gateway:f75d:8173 state=[A, B]
                com.nori.common.delivery.error.CoordinationUnavailableException: Redis coordination script execution failed
                \tat com.nori.common.Script0.run(Script.java:64)
                \tat com.nori.common.Script1.run(Script.java:64)
                \tat com.nori.common.Script2.run(Script.java:64)
                \tat com.nori.common.Script3.run(Script.java:64)
                \tat com.nori.common.Script4.run(Script.java:64)
                Caused by: org.springframework.data.redis.RedisSystemException: Error in execution
                Caused by: io.lettuce.core.RedisCommandTimeoutException""", entry.message());
    }

    @Test
    void anotherHeadBetweenThemKeepsTheExceptionAway() {
        loki.add(GATEWAY, "pod-a", at(0), head("ERROR", "", "첫 오류"));
        loki.add(GATEWAY, "pod-a", at(1), head("INFO ", "", "사이에 낀 줄"));
        loki.add(GATEWAY, "pod-a", at(2), "java.lang.IllegalStateException: INFO의 예외");
        loki.add(GATEWAY, "pod-a", at(3), head("ERROR", "", "둘째 오류"));
        loki.add(GATEWAY, "pod-a", at(4), "java.lang.IllegalArgumentException: 둘째의 예외");
        for (var result : List.of(errors(GATEWAY), service(GATEWAY))) {
            var first = result.items().getLast();
            assertEquals("첫 오류", first.message());
            assertNull(first.exceptionType());
            assertEquals("java.lang.IllegalArgumentException", result.items().getFirst().exceptionType());
            assertEquals("둘째 오류\njava.lang.IllegalArgumentException: 둘째의 예외", result.items().getFirst().message());
        }
        assertEquals("사이에 낀 줄\njava.lang.IllegalStateException: INFO의 예외", service(GATEWAY).items().get(1).message());
    }

    @Test
    void serviceReadsEveryLevelAndKeepsOnlyTheTextOfUnknownLines() {
        loki.add(GATEWAY, "p", at(0), head("INFO ", "4bf92f3577b34da6", "a=[1] [x - y] [PROCESSED=z] 끝"));
        loki.add(GATEWAY, "p", at(1), "2026-12-23 19:36:08.613 [ERROR] [] Servlet.service() threw exception [tc-gateway-app - [dispatcherServlet]] [PROCESSED=http-nio-8080-exec-1]");
        loki.add(GATEWAY, "p", at(2), "2026-12-23 19:36:08.613 [DEBUG] [] 여러 줄 본문의 첫 줄");
        loki.add(GATEWAY, "p", at(3), "\tacks = -1");
        loki.add(GATEWAY, "p", at(4), "");
        loki.add(GATEWAY, "p", at(5), head("WARN ", "", "GW_Partial 코드가 아님 kube-probe /actuator/health"));

        var result = service(GATEWAY);

        assertEquals(Status.SUCCESS, result.status());
        assertNull(result.total());
        assertEquals(Arrays.asList("WARN", null, "DEBUG", "ERROR", "INFO"), result.items().stream().map(Entry::level).toList());
        assertEquals(Arrays.asList("Session", null, null, "[dispatcherServlet]", "Session"), result.items().stream().map(Entry::logger).toList());
        assertEquals(List.of("GW_Partial 코드가 아님 kube-probe /actuator/health", "\tacks = -1", "여러 줄 본문의 첫 줄",
                "Servlet.service() threw exception", "a=[1] [x - y] [PROCESSED=z] 끝"), result.items().stream().map(Entry::message).toList());
        assertEquals("4bf92f3577b34da6", result.items().getLast().traceId());
        assertTrue(result.items().stream().allMatch(entry -> entry.eventCode() == null && entry.exceptionType() == null));
    }

    @ParameterizedTest
    @CsvSource({"HSMS_T3_TIMEOUT. eqp=ETC_004,HSMS_T3_TIMEOUT", "GW_START,GW_START", "ETC_004 처리 실패,", "CLN_003,",
            "GW_LINE_004 끊김,", "GW_T3_Timeout,", "TIMEOUT 발생,", "실패 GW_START,"})
    void eventCodeNeedsALetterAtTheStartOfEveryPart(String body, String code) {
        loki.add(GATEWAY, "p", at(0), head("WARN ", "", body));
        assertEquals(code, errors(GATEWAY).items().getFirst().eventCode());
    }

    @Test
    void serverLinesAreNeverSkippedAsHealthChecks() {
        String line = access("GET /actuator/health HTTP/1.1", 200, "kube-probe/1.32");
        loki.add(GATEWAY, "p", at(0), line);
        assertEquals(List.of(line), service(GATEWAY).items().stream().map(Entry::message).toList());
    }

    @Test
    void exceptionLinesOfAnEventBeforeThePeriodAreNotLines() {
        loki.add(GATEWAY, "p", nanos(FROM) - 1, head("ERROR", "", "구간 앞"));
        loki.add(GATEWAY, "p", nanos(FROM), "java.lang.IllegalStateException: 구간 앞의 예외");
        assertEquals(Status.EMPTY, service(GATEWAY).status());
        assertEquals(Status.EMPTY, errors(GATEWAY).status());
        assertNull(errors(GATEWAY).total());
    }

    @Test
    void frontUsesTheResponseCodeAndSkipsHealthChecks() {
        loki.add(FRONT, "p", at(0), access("GET / HTTP/1.1", 200, "kube-probe/1.32"));
        loki.add(FRONT, "p", at(1), access("GET /actuator/health HTTP/1.1", 200, "curl"));
        loki.add(FRONT, "p", at(2), access("GET /api/eqp HTTP/1.1", 502, "Mozilla"));
        loki.add(FRONT, "p", at(3), access("GET /a?code=500 HTTP/1.1", 302, "Mozilla"));
        loki.add(FRONT, "p", at(4), access("GET /none HTTP/1.1", 404, "Mozilla"));

        var errors = errors(FRONT);
        assertEquals(List.of("WARN", "ERROR"), errors.items().stream().map(Entry::level).toList());
        assertEquals(access("GET /api/eqp HTTP/1.1", 502, "Mozilla"), errors.items().getLast().message());
        assertEquals(new Total(2, time(2), time(4)), errors.total());
        assertEquals(Arrays.asList("WARN", null, "ERROR"), service(FRONT).items().stream().map(Entry::level).toList());
    }

    @Test
    void oneHundredLinesAreCompleteAndTheNextOneIsAMissingRange() {
        for (int i = 0; i < 100; i++) loki.add(GATEWAY, "p", at(i * 10), head("INFO ", "", "줄 " + i));
        assertEquals(Status.SUCCESS, service(GATEWAY).status());
        for (int i = 100; i < 130; i++) loki.add(GATEWAY, "p", at(i * 10), head("INFO ", "", "줄 " + i));

        var result = service(GATEWAY);

        assertEquals(Status.PARTIAL, result.status());
        assertEquals(100, result.items().size());
        assertEquals("줄 129", result.items().getFirst().message());
        assertEquals("줄 30", result.items().getLast().message());
        assertEquals(List.of(TcAiSourceResult.ITEM_LIMIT), result.missingReasons());
        assertEquals(List.of(new Range(FROM, time(29 * 10 + 1))), result.missingRanges());
    }

    /** 한 쪽(1,000줄)보다 많은 줄이 한 시각에 있어도 빠뜨리거나 두 번 세지 않습니다. */
    @Test
    void errorsBeyondTheLimitAreStillCountedExactly() {
        for (int i = 0; i < 300; i++) loki.add(GATEWAY, "p", at(i), head("WARN ", "", "오래된 " + i));
        for (int i = 0; i < 1_500; i++) loki.add(GATEWAY, "p", at(1_000), head("WARN ", "", "같은 시각 " + i));
        for (int i = 0; i < 700; i++) loki.add(GATEWAY, "p", at(2_000 + i), head("WARN ", "", "최신 " + i));

        var result = errors(GATEWAY);

        assertEquals(Status.PARTIAL, result.status());
        assertEquals(500, result.items().size());
        assertEquals("최신 699", result.items().getFirst().message());
        assertEquals("최신 200", result.items().getLast().message());
        assertEquals(new Total(2_500, time(0), time(2_699)), result.total());
        assertEquals(List.of(TcAiSourceResult.ITEM_LIMIT), result.missingReasons());
        assertEquals(List.of(new Range(FROM, time(2_200))), result.missingRanges());
    }

    @Test
    void anInstantThatCannotBeReadFullyIsMissing() {
        for (int i = 0; i < 5_001; i++) loki.add(FRONT, "p", at(5), access("GET /" + i + " HTTP/1.1", 500, "Mozilla"));
        loki.add(FRONT, "p", at(9), access("GET /new HTTP/1.1", 500, "Mozilla"));
        var result = errors(FRONT);
        assertEquals(Status.PARTIAL, result.status());
        assertNull(result.total());
        assertTrue(result.missingReasons().contains("tc-ui-front:sameInstant"));
        assertEquals(List.of(new Range(FROM, time(6))), result.missingRanges());
    }

    @Test
    void largeLinesAreReadInSmallerPages() {
        String text = "가".repeat(7_000);
        for (int i = 0; i < 600; i++) loki.add(GATEWAY, "p", at(i), head("WARN ", "", i + text));
        var result = errors(GATEWAY);
        assertEquals(new Total(600, time(0), time(599)), result.total());
        assertEquals(500, result.items().size());
    }

    @Test
    void servicesAreMergedNewestFirstUnderOneLimitAndTotal() {
        for (int i = 0; i < 80; i++) {
            loki.add(GATEWAY, "g", at(i * 2), head("INFO ", "", "g" + i));
            loki.add("tc-business", "b", at(i * 2 + 1), head("ERROR", "", "b" + i));
        }
        loki.add(FRONT, "f", at(1_000), access("GET / HTTP/1.1", 500, "Mozilla"));
        var services = services(GATEWAY, "tc-business", FRONT);

        var all = logs.service(services, FROM, NOW, deadline());
        assertEquals(100, all.items().size());
        assertEquals(List.of(FRONT, "tc-business", GATEWAY, "tc-business"), all.items().subList(0, 4).stream().map(Entry::service).toList());
        assertEquals(all.items().stream().map(Entry::time).sorted((a, b) -> b.compareTo(a)).toList(), all.items().stream().map(Entry::time).toList());
        // 161줄 가운데 최신 100줄 다음 줄이 처음 빠진 줄입니다.
        assertEquals(List.of(new Range(FROM, time(61))), all.missingRanges());
        assertEquals(new Total(81, time(1), time(1_000)), logs.errors(services, FROM, NOW, deadline()).total());
    }

    @Test
    void oneFailingServiceIsNamedAndTheOthersAreKept() {
        loki.add(GATEWAY, "g", at(0), head("ERROR", "", "읽은 줄"));
        loki.fail(query -> query.service().equals("tc-business"), FakeLoki.body(503, "비밀 본문"));
        var result = logs.errors(services(GATEWAY, "tc-business"), FROM, NOW, deadline());
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(1, result.items().size());
        assertNull(result.total());
        assertEquals(List.of("tc-business:source"), result.missingReasons());
        assertEquals(List.of(new Range(FROM, NOW)), result.missingRanges());
    }

    @Test
    void oneFailingPeriodIsMissingAndTheOthersAreKept() {
        Instant from = NOW.minus(Duration.ofHours(72));
        loki.add(GATEWAY, "g", nanos(NOW.minus(Duration.ofHours(1))), head("ERROR", "", "최근"));
        loki.add(GATEWAY, "g", nanos(NOW.minus(Duration.ofHours(30))), head("ERROR", "", "실패 구간"));
        loki.add(GATEWAY, "g", nanos(NOW.minus(Duration.ofHours(60))), head("ERROR", "", "예전"));
        var gap = new Range(NOW.minus(Duration.ofHours(48)), NOW.minus(Duration.ofHours(24)));
        loki.fail(query -> query.from() == nanos(gap.from()), FakeLoki.body(500, ""));
        var result = logs.errors(services(GATEWAY), from, NOW, deadline());
        assertEquals(List.of("최근", "예전"), result.items().stream().map(Entry::message).toList());
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of(gap), result.missingRanges());
        assertNull(result.total());
    }

    @Test
    void exceptionLinesDoNotCrossAnUnreadPeriod() {
        Instant recent = NOW.minus(Duration.ofHours(24));
        loki.add(GATEWAY, "g", nanos(NOW.minus(Duration.ofHours(49))), head("ERROR", "", "예전 오류"));
        loki.add(GATEWAY, "g", nanos(recent) - 1, head("ERROR", "", "읽지 못한 오류"));
        loki.add(GATEWAY, "g", nanos(recent), "java.lang.IllegalStateException: 읽지 못한 오류의 예외");
        loki.fail(query -> query.to() == nanos(recent), FakeLoki.body(500, ""));
        var result = logs.service(services(GATEWAY), NOW.minus(Duration.ofHours(72)), NOW, deadline());
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("예전 오류"), result.items().stream().map(Entry::message).toList());
        assertNull(result.items().getFirst().exceptionType());
    }

    @Test
    void unreadExceptionLinesAreReportedInsteadOfLookingAbsent() {
        loki.add(GATEWAY, "g", at(0), head("ERROR", "", "오류"));
        loki.fail(query -> query.filter().contains("Caused by"), FakeLoki.body(500, ""));
        var result = errors(GATEWAY);
        assertEquals("오류", result.items().getFirst().message());
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("tc-gateway:exceptionLines"), result.missingReasons());
        assertEquals(List.of(new Range(AT, AT.plusSeconds(1))), result.missingRanges());
        assertNull(result.total());
    }

    @Test
    void retentionSplitsThePeriod() {
        Instant oldest = NOW.minus(Duration.ofHours(720));
        loki.add(GATEWAY, "g", at(0), head("ERROR", "", "보관 안"));
        var partial = logs.errors(services(GATEWAY), oldest.minusSeconds(60), NOW, deadline());
        assertEquals(Status.PARTIAL, partial.status());
        assertEquals(List.of("retention"), partial.missingReasons());
        assertEquals(oldest.minusSeconds(60), partial.missingRanges().getFirst().from());
        assertTrue(Duration.between(oldest, partial.missingRanges().getFirst().to()).compareTo(Duration.ofMinutes(5)) < 0);
        assertEquals(1, partial.items().size());
        assertNull(partial.total());

        loki.queries.clear();
        var outside = logs.errors(services(GATEWAY), Instant.EPOCH, oldest, deadline());
        assertEquals(Status.OUT_OF_RETENTION, outside.status());
        assertEquals(List.of(new Range(Instant.EPOCH, oldest)), outside.missingRanges());
        assertEquals(Status.EMPTY, logs.errors(services(GATEWAY), NOW.plusSeconds(3600), NOW.plusSeconds(7200), deadline()).status());
        assertEquals(List.of(), loki.queries);
    }

    @Test
    void futureEndIsReadUntilNowWithoutAMissingRange() {
        loki.add(GATEWAY, "g", at(0), head("ERROR", "", "지금까지"));
        assertEquals(Status.SUCCESS, logs.errors(services(GATEWAY), FROM, NOW.plus(Duration.ofDays(1)), deadline()).status());
        assertTrue(loki.queries.stream().allMatch(query -> query.to() < nanos(NOW.plus(Duration.ofMinutes(5)))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "ETC_00; eqp=ETC_00 연결; eqp=ETC_004 연결", "ETC_004; ETC_004가 끊김; XETC_004 끊김", "ETC_004; [ETC_004]; ETC_004_B",
            "A.B*(1)+; id A.B*(1)+ 끝; id AXB*(1)+ 끝", "Q\"\\d$; `x=Q\"\\d$, y`; x=Q\"5$", "세정기1; 세정기1의 상태; 세정기12의 상태",
            "세정기; 설비 세정기 상태; 대형세정기 상태"})
    void equipmentIsAWholeWordAndSafelyQuoted(String eqpId, String matching, String other) {
        loki.add(GATEWAY, "g", at(0), head("INFO ", "", matching));
        loki.add("tc-simulator", "s", at(1), head("INFO ", "", other));
        var result = logs.equipment(eqpId, FROM, NOW, deadline());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(matching), result.items().stream().map(Entry::message).toList());
    }

    @Test
    void equipmentReadsTheServersAndKeepsAnExceptionLineOnce() {
        loki.add("tc-business", "b", at(0), head("ERROR", "", "ETC_004 처리 실패"));
        loki.add("tc-business", "b", at(1), "java.lang.IllegalStateException: ETC_004 없음");
        loki.add(FRONT, "f", at(2), access("GET /eqp/ETC_004 HTTP/1.1", 500, "Mozilla"));
        loki.add(GATEWAY, "g", at(3), "java.lang.IllegalStateException: ETC_004 머리 줄에는 ID 없음");
        var result = logs.equipment("ETC_004", FROM, NOW, deadline());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("java.lang.IllegalStateException: ETC_004 머리 줄에는 ID 없음",
                "ETC_004 처리 실패\njava.lang.IllegalStateException: ETC_004 없음"), result.items().stream().map(Entry::message).toList());
        assertEquals("java.lang.IllegalStateException", result.items().getLast().exceptionType());
        assertTrue(loki.queries.stream().noneMatch(query -> query.service().equals(FRONT)));
    }

    static Stream<Arguments> brokenAnswers() {
        return Stream.of(Arguments.of("5xx", FakeLoki.body(500, "비밀 본문")), Arguments.of("깨진 JSON", FakeLoki.body(200, "{\"status\":")),
                Arguments.of("다른 결과 종류", FakeLoki.body(200, "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[]}}")),
                Arguments.of("다른 app", FakeLoki.body(200, stream("tc", "다른-app"))),
                Arguments.of("다른 namespace", FakeLoki.body(200, stream("prod", GATEWAY))),
                Arguments.of("너무 큰 응답", (FakeLoki.Answer) exchange -> {
                    exchange.sendResponseHeaders(200, 0);
                    for (int i = 0; i < 9; i++) exchange.getResponseBody().write(new byte[1024 * 1024]);
                }));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("brokenAnswers")
    void brokenSourceIsUnavailable(String name, FakeLoki.Answer answer) {
        loki.fail(query -> true, answer);
        for (var result : List.of(errors(GATEWAY), service(GATEWAY), logs.equipment("ETC_004", FROM, NOW, deadline()))) {
            assertEquals(Status.SOURCE_UNAVAILABLE, result.status());
        }
    }

    @Test
    void refusedConnectionIsUnavailable() {
        loki.close();
        assertEquals(Status.SOURCE_UNAVAILABLE, errors(GATEWAY).status());
    }

    @Test
    void slowSourceIsATimeoutAtTheDeadlineAndUnavailableBeforeIt() {
        loki.fail(query -> true, exchange -> {
            // 헤더만 먼저 보내고 본문을 늦춥니다.
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().flush();
            Thread.sleep(10_000);
        });
        var deadline = clock.instant().plusSeconds(2);
        assertEquals(Status.TIMEOUT, logs.errors(services(GATEWAY), FROM, NOW, deadline).status());
        assertTrue(clock.instant().isBefore(deadline), "기한 전에 돌려줘야 합니다.");
        assertEquals(Status.TIMEOUT, logs.errors(services(GATEWAY), FROM, NOW, clock.instant()).status());
        try (var impatient = adapter(Duration.ofMillis(100))) {
            assertEquals(Status.SOURCE_UNAVAILABLE, impatient.errors(services(GATEWAY), FROM, NOW, deadline()).status());
        }
    }

    @Test
    void deadlineInTheMiddleKeepsWhatWasRead() {
        Instant boundary = NOW.minus(Duration.ofHours(24));
        loki.add(GATEWAY, "g", at(0), head("INFO ", "", "읽은 줄"));
        loki.fail(query -> query.to() <= nanos(boundary), exchange -> Thread.sleep(10_000));
        var result = logs.service(services(GATEWAY), NOW.minus(Duration.ofHours(48)), NOW, clock.instant().plusMillis(1_500));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(1, result.items().size());
        assertEquals(List.of("tc-gateway:deadline"), result.missingReasons());
        assertEquals(List.of(new Range(NOW.minus(Duration.ofHours(48)), boundary)), result.missingRanges());
    }

    @Test
    void interruptedReadStopsAsATimeout() {
        loki.fail(query -> true, exchange -> Thread.sleep(10_000));
        Thread.currentThread().interrupt();
        assertEquals(Status.TIMEOUT, errors(GATEWAY).status());
        assertTrue(Thread.interrupted());
    }

    @Test
    void refsAreStableDistinctAndSurviveMasking() {
        loki.add(GATEWAY, "pod-a", at(0), head("ERROR", "", "같은 본문"));
        loki.add(GATEWAY, "pod-b", at(0), head("ERROR", "", "같은 본문"));
        var refs = errors(GATEWAY).items().stream().map(Entry::ref).toList();
        assertEquals(refs, service(GATEWAY).items().stream().map(Entry::ref).toList());
        assertEquals(2, refs.stream().distinct().count());
        for (String ref : refs) {
            assertTrue(ref.matches("log:tc-gateway:" + at(0) + ":[0-9a-f]{16}"), ref);
            assertEquals(ref, TcAiTextMasker.mask(ref));
        }
    }

    // ---- 낱말 검색

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "redis; GW_REDIS_DOWN 연결 끊김; GW_KAFKA_DOWN 연결 끊김", "ReDiS; redis timeout; radis timeout", "a.b*(1)+?; x a.b*(1)+? y; x aXb*(1)+? y",
            "[x]{2}|^$; id [x]{2}|^$ 끝; id xx 끝", "\"id\":\"7\"; {\"id\":\"7\"}; {id:7}", "C:\\tmp\\n; 경로 C:\\tmp\\n1; 경로 C:/tmp/n1",
            "연결 실패; 서버 연결 실패함; 연결은 실패", "\\d+; 식 \\d+ 오류; 식 55 오류"})
    void wordsAreFoundLiterallyIgnoringCase(String word, String matching, String other) {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", matching));
        loki.add(GATEWAY, "g", at(1), head("WARN ", "", other));
        for (var result : List.of(searchErrors(GATEWAY, word), searchService(GATEWAY, word))) {
            assertEquals(Status.SUCCESS, result.status());
            assertEquals(List.of(matching), messages(result));
            assertEquals(new Total(1, AT, AT), result.total());
        }
    }

    @Test
    void everyWordIsNeededAndTheStorageFiltersThemFirst() {
        loki.add(GATEWAY, "g", at(0), head("INFO ", "", "alpha beta gamma"));
        loki.add(GATEWAY, "g", at(1), head("ERROR", "", "gamma ALPHA"));
        loki.add(GATEWAY, "g", at(2), head("INFO ", "", "alpha"));
        assertEquals(List.of("gamma ALPHA", "alpha beta gamma"), messages(searchService(GATEWAY, "Alpha", "gamma")));
        assertEquals(List.of("alpha beta gamma"), messages(searchService(GATEWAY, "gamma", "alpha", "beta")));
        assertEquals(List.of("gamma ALPHA"), messages(searchErrors(GATEWAY, "alpha", "gamma")));
        assertTrue(loki.queries.stream().allMatch(query -> query.filter().contains("Caused by") || query.filter().contains("(?i:alpha)")
                || query.filter().contains("(?i:Alpha)")));
    }

    /** 앱 이름·스레드·레벨·줄 앞의 시각은 보여 주는 본문이 아닙니다. */
    @ParameterizedTest
    @CsvSource({"tc-gateway-app", "PROCESSED", "main", "WARN", "2026-12-23", "19:36"})
    void placesAroundTheMessageAreNotResults(String word) {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", "본문"));
        assertEquals(new TcAiSourceResult<Entry>(Status.EMPTY, List.of(), List.of(), List.of()), searchErrors(GATEWAY, word));
        assertEquals(Status.EMPTY, searchService(GATEWAY, word).status());
    }

    @ParameterizedTest
    @CsvSource({"session", "4bf92f3577", "GW_START", "SocketException"})
    void loggerTraceEventCodeAndExceptionNameAreSearched(String word) {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "4bf92f3577b34da6", "GW_START. 시작"));
        loki.add(GATEWAY, "g", at(1), "java.net.SocketException");
        assertEquals(List.of("GW_START. 시작\njava.net.SocketException"), messages(searchErrors(GATEWAY, word)));
    }

    @Test
    void wordsOnlyInExceptionLinesReturnTheHeadOnce() {
        loki.add(GATEWAY, "g", at(0), head("ERROR", "", "처리 실패"));
        loki.add(GATEWAY, "other", at(1), head("ERROR", "", "다른 pod"));
        loki.add(GATEWAY, "g", at(1), "java.lang.IllegalStateException: REDIS 끊김");
        loki.add(GATEWAY, "g", at(2), "\tat com.nori.Redis.read(Redis.java:1)");
        loki.add(GATEWAY, "g", at(3), "\tat org.example.OnlyInHiddenFrame.run(A.java:1)");
        loki.add(GATEWAY, "g", at(10), head("INFO ", "", "REDIS 재연결"));
        loki.add(GATEWAY, "g", at(11), "java.lang.IllegalStateException: redis 다시 끊김");
        String failed = "처리 실패\njava.lang.IllegalStateException: REDIS 끊김\n\tat com.nori.Redis.read(Redis.java:1)";

        var errors = searchErrors(GATEWAY, "redis");
        assertEquals(List.of(failed), messages(errors));
        assertEquals("java.lang.IllegalStateException", errors.items().getFirst().exceptionType());
        assertEquals(new Total(1, AT, AT), errors.total());

        var all = searchService(GATEWAY, "redis");
        assertEquals(Status.SUCCESS, all.status());
        assertEquals(List.of("REDIS 재연결\njava.lang.IllegalStateException: redis 다시 끊김", failed), messages(all));
        assertEquals(new Total(2, time(0), time(10)), all.total());
        // 낱말이 머리 줄과 예외 줄에 나뉘어 있어도 같은 로그입니다.
        assertEquals(List.of(failed), messages(searchService(GATEWAY, "redis", "처리")));
        // 보여 주지 않는 줄에만 있는 낱말은 결과가 아닙니다.
        assertEquals(Status.EMPTY, searchService(GATEWAY, "OnlyInHiddenFrame").status());
    }

    @Test
    void exceptionLinesWithoutAHeadAreLinesUnlessTheEventIsBeforeThePeriod() {
        loki.add(GATEWAY, "g", nanos(FROM) - 1, head("ERROR", "", "구간 앞"));
        loki.add(GATEWAY, "g", nanos(FROM), "java.lang.IllegalStateException: REDIS 구간 앞의 예외");
        assertEquals(Status.EMPTY, searchService(GATEWAY, "REDIS").status());
        loki.add(GATEWAY, "g", at(0), "java.lang.IllegalStateException: REDIS 머리 줄 없음");
        assertEquals(List.of("java.lang.IllegalStateException: REDIS 머리 줄 없음"), messages(searchService(GATEWAY, "REDIS")));
        assertEquals(Status.EMPTY, searchErrors(GATEWAY, "REDIS").status());
    }

    @Test
    void equipmentAndWordsMayBeOnDifferentLinesOfOneEvent() {
        loki.add("tc-business", "b", at(0), head("ERROR", "", "ETC_004 처리 실패"));
        loki.add("tc-business", "b", at(1), "java.lang.IllegalStateException: REDIS 끊김");
        loki.add(GATEWAY, "g", at(20), head("WARN ", "", "REDIS 끊김"));
        loki.add(GATEWAY, "g", at(21), "java.lang.IllegalStateException: ETC_004 없음");
        loki.add(GATEWAY, "g", at(30), head("WARN ", "", "ETC_0041 REDIS 끊김"));
        loki.add(GATEWAY, "g", at(40), head("INFO ", "", "ETC_004 redis 정상"));
        loki.add(FRONT, "f", at(50), access("GET /ETC_004?q=redis HTTP/1.1", 500, "Mozilla"));
        var result = logs.searchEquipment("ETC_004", List.of("Redis"), FROM, NOW, deadline());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("ETC_004 redis 정상", "REDIS 끊김\njava.lang.IllegalStateException: ETC_004 없음",
                "ETC_004 처리 실패\njava.lang.IllegalStateException: REDIS 끊김"), messages(result));
        assertEquals(new Total(3, time(0), time(40)), result.total());
    }

    @Test
    void frontAccessLinesAreSearchedWithoutHealthChecks() {
        loki.add(FRONT, "f", at(0), access("GET /api/eqp HTTP/1.1", 502, "Mozilla"));
        loki.add(FRONT, "f", at(1), access("GET /api/eqp HTTP/1.1", 200, "Mozilla"));
        loki.add(FRONT, "f", at(2), access("GET /api/eqp HTTP/1.1", 200, "kube-probe/1.32"));
        assertEquals(new Total(1, AT, AT), searchErrors(FRONT, "/API/eqp").total());
        assertEquals(new Total(2, time(0), time(1)), searchService(FRONT, "/API/eqp").total());
    }

    /** 가려서 보여 주지 않는 값을 낱말로 맞혀 볼 수 없습니다. */
    @Test
    void maskedValuesCannotBeProbed() {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", "로그인 password=fake-value " + "가".repeat(2_500) + " 끝낱말"));
        assertEquals(Status.EMPTY, searchErrors(GATEWAY, "fake-value").status());
        assertEquals(1, searchErrors(GATEWAY, "로그인").items().size());
        assertEquals(1, searchErrors(GATEWAY, "끝낱말").items().size());
    }

    /** 저장소가 준 줄이 아니라 확인을 통과한 줄만 셉니다. */
    @Test
    void matchesBeyondTheLimitAreCountedExactly() {
        for (int i = 0; i < 1_300; i++) loki.add(GATEWAY, "g", at(i * 10), head("INFO ", "", (i % 2 == 0 ? "main 줄 " : "줄 ") + i));
        loki.add(GATEWAY, "g", at(5), head("INFO ", "", "예외가 있는 줄"));
        loki.add(GATEWAY, "g", at(6), "java.lang.IllegalStateException: MAIN 실패");
        var result = searchService(GATEWAY, "main");
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of(TcAiSourceResult.ITEM_LIMIT), result.missingReasons());
        assertEquals(100, result.items().size());
        assertEquals("main 줄 1298", result.items().getFirst().message());
        assertEquals("main 줄 1100", result.items().getLast().message());
        assertEquals(new Total(651, time(0), time(12_980)), result.total());
        assertEquals(List.of(new Range(FROM, time(10_981))), result.missingRanges());
    }

    @Test
    void nothingFoundIsCertainOnlyWhenEverythingWasRead() {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", "본문"));
        var services = services(GATEWAY, "tc-business");
        assertEquals(Status.EMPTY, logs.searchErrors(services, List.of("REDIS"), FROM, NOW, deadline()).status());

        loki.fail(query -> query.service().equals("tc-business") && !query.filter().contains("Caused by"), FakeLoki.body(503, ""));
        var partial = logs.searchErrors(services, List.of("본문"), FROM, NOW, deadline());
        assertEquals(Status.PARTIAL, partial.status());
        assertEquals(List.of("본문"), messages(partial));
        assertEquals(List.of("tc-business:source"), partial.missingReasons());
        assertEquals(List.of(new Range(FROM, NOW)), partial.missingRanges());
        assertNull(partial.total());
    }

    @Test
    void unreadExceptionLinesLeaveTheSearchIncomplete() {
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", "본문"));
        loki.fail(query -> query.filter().contains("Caused by"), FakeLoki.body(500, ""));
        var result = searchErrors(GATEWAY, "REDIS");
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("tc-gateway:exceptionLines"), result.missingReasons());
        assertEquals(List.of(new Range(FROM, NOW)), result.missingRanges());
    }

    @Test
    void searchKeepsRetentionDeadlineAndSourceFailures() {
        Instant oldest = NOW.minus(Duration.ofHours(720));
        loki.add(GATEWAY, "g", at(0), head("WARN ", "", "본문"));
        var clipped = logs.searchErrors(services(GATEWAY), List.of("본문"), oldest.minusSeconds(60), NOW, deadline());
        assertEquals(List.of("retention"), clipped.missingReasons());
        assertEquals(1, clipped.items().size());
        assertNull(clipped.total());
        assertEquals(Status.OUT_OF_RETENTION, logs.searchService(services(GATEWAY), List.of("본문"), Instant.EPOCH, oldest, deadline()).status());
        assertEquals(Status.TIMEOUT, logs.searchErrors(services(GATEWAY), List.of("본문"), FROM, NOW, clock.instant()).status());

        loki.fail(query -> query.to() <= nanos(NOW.minus(Duration.ofHours(24))), exchange -> Thread.sleep(10_000));
        var late = logs.searchErrors(services(GATEWAY), List.of("본문"), NOW.minus(Duration.ofHours(48)), NOW, clock.instant().plusMillis(1_500));
        assertEquals(Status.PARTIAL, late.status());
        assertEquals(List.of("본문"), messages(late));
        assertTrue(late.missingReasons().contains("tc-gateway:deadline"));

        loki.fail(query -> true, FakeLoki.body(500, ""));
        assertEquals(Status.SOURCE_UNAVAILABLE, searchErrors(GATEWAY, "본문").status());
    }

    private TcAiSourceResult<Entry> searchErrors(String service, String... words) {
        return logs.searchErrors(services(service), List.of(words), FROM, NOW, deadline());
    }

    private TcAiSourceResult<Entry> searchService(String service, String... words) {
        return logs.searchService(services(service), List.of(words), FROM, NOW, deadline());
    }

    private static List<String> messages(TcAiSourceResult<Entry> result) {
        return result.items().stream().map(Entry::message).toList();
    }

    private LokiLogAdapter adapter(Duration requestTimeout) {
        return new LokiLogAdapter(loki.url() + "/", "tc", Duration.ofHours(720), requestTimeout, clock);
    }

    private TcAiSourceResult<Entry> errors(String service) {
        return logs.errors(services(service), FROM, NOW, deadline());
    }

    private TcAiSourceResult<Entry> service(String service) {
        return logs.service(services(service), FROM, NOW, deadline());
    }

    private Instant deadline() {
        return clock.instant().plusSeconds(60);
    }

    private static SequencedSet<String> services(String... names) {
        return new LinkedHashSet<>(List.of(names));
    }

    private static String head(String level, String trace, String body) {
        return "2026-12-23 19:36:08.613 [" + level + "] [" + trace + "] " + body + " [tc-gateway-app - Session] [PROCESSED=main]";
    }

    private static String access(String request, int status, String agent) {
        return "10.244.3.241 - - [24/Dec/2026:07:53:51 +0900] \"" + request + "\" " + status + " 842 \"-\" \"" + agent + "\"";
    }

    private static String stream(String namespace, String app) {
        return "{\"status\":\"success\",\"data\":{\"resultType\":\"streams\",\"result\":[{\"stream\":{\"namespace\":\"" + namespace
                + "\",\"app\":\"" + app + "\",\"pod\":\"p\"},\"values\":[[\"" + at(0) + "\",\"줄\"]]}]}}";
    }

    private static long nanos(Instant time) {
        return time.getEpochSecond() * 1_000_000_000L + time.getNano();
    }

    private static long at(long offset) {
        return nanos(AT) + offset;
    }

    private static Instant time(long offset) {
        return AT.plusNanos(offset);
    }
}
