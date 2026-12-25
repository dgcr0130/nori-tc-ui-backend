package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.ai.source.TcAiCodePort;
import com.nori.tc.ui.core.ai.source.TcAiLogPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import com.nori.tc.ui.core.ai.source.TcAiTracePort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 원천 포트의 결과가 계약 필드와 상태로 옮겨지는지, 포트가 없을 때 원천 이용 불가로 답하는지 확인합니다. */
class TcAiSourceToolTest {
    private static final Instant FROM = Instant.parse("2026-12-24T00:00:00Z");
    private static final Instant TO = FROM.plusSeconds(3600);
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final TcAiLogPort logs = mock(TcAiLogPort.class);
    private final TcAiTracePort traces = mock(TcAiTracePort.class);
    private final TcAiCodePort code = mock(TcAiCodePort.class);

    @ParameterizedTest
    @EnumSource(value = TcAiPublicTool.class, names = {"OVERVIEW", "DEPLOYS", "QUARANTINE", "REPAIR_TASKS",
            "LOG_ERRORS", "LOG_SERVICE", "LOG_EQUIPMENT", "LOG_SEARCH_ERRORS", "LOG_SEARCH_SERVICE", "LOG_SEARCH_EQUIPMENT",
            "TRACE_READ", "TRACE_SEARCH", "CODE_SEARCH", "CODE_READ"})
    void toolsWithoutASourceAnswerUnavailable(TcAiPublicTool tool) {
        TcAiToolConfigurations.runner().run(context -> {
            var registration = context.getBeansOfType(AiToolRegistration.class).values().stream()
                    .filter(candidate -> candidate.toolId().equals(tool.id())).findFirst().orElseThrow();
            var result = handle(registration, tool, arguments(tool));
            assertEquals(AiToolResult.Status.SOURCE_UNAVAILABLE, result.status());
            assertEquals(503, envelope(tool, result).http());
            assertEquals(AiToolResult.Status.FAILED, handle(registration, tool, Map.of("unknown", "x")).status());
            var denied = registration.handler().handle(new AiToolCall("TC", "job", tool.id(), "7", Set.of(), arguments(tool),
                    List.of(), Instant.now().plusSeconds(30), FROM));
            assertEquals(AiToolResult.Status.DENIED, denied.status());
        });
    }

    @Test
    void logErrorsPutTheTotalFirstAndMaskTheMessage() {
        var entry = new TcAiLogPort.Entry("log:tc-gateway:1", TO.minusSeconds(1), "tc-gateway", "ERROR", "Session", null,
                "java.net.SocketException", TRACE, "eqp=ETC_001 password=fake\n\tat com.nori.tc.Session.read(Session.java:1)");
        when(logs.errors(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(entry), List.of(),
                List.of(), new Total(1, entry.time(), entry.time())));
        var result = log(Set.of(), "ALL");
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(new AiToolItem("summary", "승인된 업무 자료", Map.of("total", Map.of("count", 1L,
                "firstAt", entry.time().toString(), "lastAt", entry.time().toString())), null), result.items().getFirst());
        var row = result.items().getLast();
        assertEquals("log:tc-gateway:1", row.ref());
        assertEquals(entry.time(), row.time());
        assertEquals(Map.of("service", "tc-gateway", "level", "ERROR", "logger", "Session", "occurredAt", entry.time().toString(),
                "exceptionType", "java.net.SocketException", "traceId", TRACE,
                "message", "eqp=ETC_001 [마스킹]\n\tat com.nori.tc.Session.read(Session.java:1)"), row.values());
        assertEquals(200, envelope(TcAiPublicTool.LOG_ERRORS, result).http());
        // 포트는 ALL이 아니라 실제 서비스 이름을 받습니다.
        verify(logs).errors(eq(new LinkedHashSet<>(List.of("tc-gateway", "tc-business", "tc-ui-backend", "tc-ui-front", "tc-simulator"))),
                eq(FROM), eq(TO), any());
    }

    @Test
    void truncatedLogsKeepTheTotalAndNinetyNineNewestRows() {
        var entries = IntStream.range(0, 150).mapToObj(i -> new TcAiLogPort.Entry("log:" + i, TO.minusSeconds(i + 1), "tc-gateway",
                "WARN", null, null, null, null, "줄 " + i)).toList();
        when(logs.errors(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.PARTIAL, entries,
                List.of(TcAiSourceResult.ITEM_LIMIT), List.of(new Range(FROM, TO.minusSeconds(150))), new Total(900, FROM, TO.minusSeconds(1))));
        var root = JSON.readTree(envelope(TcAiPublicTool.LOG_ERRORS, log(Set.of(), "tc-gateway")).body());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals(List.of("itemLimit", "truncatedItems"), JSON.convertValue(root.get("missingFields"), List.class));
        assertEquals(100, root.at("/data/items").size());
        assertEquals(900, root.at("/data/items/0/values/total/count").asInt());
        assertEquals("log:98", root.at("/data/items/99/ref").asString());
        assertEquals(2, root.at("/retentionMeta/missingRanges").size());
    }

    @Test
    void blockedTotalAndTimeFieldsDisappearWithTheItemTime() {
        var entry = new TcAiLogPort.Entry("log:1", FROM, "tc-gateway", "WARN", null, null, null, null, "본문");
        when(logs.errors(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(entry), List.of(),
                List.of(), new Total(1, FROM, FROM)));
        var result = log(Set.of("total.count", "total.firstAt", "total.lastAt", "occurredAt"), "tc-gateway");
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertEquals(List.of("log:1"), result.items().stream().map(AiToolItem::ref).toList());
        assertNull(result.items().getFirst().time());
        assertEquals(Map.of("service", "tc-gateway", "level", "WARN", "message", "본문"), result.items().getFirst().values());
    }

    @Test
    void sourceStatusesReasonsAndRangesReachTheCaller() {
        var range = new Range(FROM, FROM.plusSeconds(60));
        when(logs.service(any(), any(), any(), any())).thenReturn(
                new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()),
                new TcAiSourceResult<>(Status.PARTIAL, List.of(), List.of("retention"), List.of(range)),
                new TcAiSourceResult<>(Status.OUT_OF_RETENTION, List.of(), List.of(), List.of(new Range(FROM, TO))),
                new TcAiSourceResult<>(Status.SOURCE_UNAVAILABLE, List.of(), List.of(), List.of()),
                new TcAiSourceResult<>(Status.TIMEOUT, List.of(), List.of(), List.of()));
        var tool = new TcAiLogToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(logs)).tcAiLogService();
        var results = IntStream.range(0, 5).mapToObj(i -> handle(tool, TcAiPublicTool.LOG_SERVICE, arguments(TcAiPublicTool.LOG_SERVICE))).toList();
        assertEquals(List.of("EMPTY", "PARTIAL", "OUT_OF_RETENTION", "SOURCE_UNAVAILABLE", "TIMEOUT"),
                results.stream().map(result -> result.status().name()).toList());
        assertEquals(List.of("retention"), results.get(1).missingFields());
        assertEquals(List.of(new AiToolResult.TimeRange(FROM, FROM.plusSeconds(60))), results.get(1).retentionMeta().missingRanges());
        assertEquals(List.of(200, 200, 200, 503, 504),
                results.stream().map(result -> envelope(TcAiPublicTool.LOG_SERVICE, result).http()).toList());
    }

    @Test
    void resultAfterTheDeadlineIsATimeout() {
        when(code.search(any(), any())).thenReturn(new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()));
        var tool = new TcAiCodeToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(code)).tcAiCodeSearch();
        var result = tool.handler().handle(new AiToolCall("TC", "job", tool.toolId(), "7", Set.of("AI_CODE_READ"),
                Map.of("symbol", "Session"), List.of(), Instant.EPOCH, FROM));
        assertEquals(AiToolResult.Status.TIMEOUT, result.status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-12-24T01:00:00Z", "2026-12-24T09:00:00+09:00", "2026-12-24", "2026-13-24T00:00:00Z"})
    void invalidPeriodIsRejectedBeforeReading(String from) {
        var input = new HashMap<>(arguments(TcAiPublicTool.LOG_ERRORS));
        input.put("from", from);
        var tool = new TcAiLogToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(logs)).tcAiLogErrors();
        assertEquals(AiToolResult.Status.FAILED, handle(tool, TcAiPublicTool.LOG_ERRORS, input).status());
        input.put("from", null);
        assertEquals(AiToolResult.Status.FAILED, handle(tool, TcAiPublicTool.LOG_ERRORS, input).status());
        verifyNoInteractions(logs);
    }

    @Test
    void equipmentLogsUseTheEquipment() {
        when(logs.equipment(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()));
        var tool = new TcAiLogToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(logs)).tcAiLogEquipment();
        assertEquals(AiToolResult.Status.EMPTY, handle(tool, TcAiPublicTool.LOG_EQUIPMENT, arguments(TcAiPublicTool.LOG_EQUIPMENT)).status());
        verify(logs).equipment(eq("ETC_001"), eq(FROM), eq(TO), any());
    }

    @Test
    void traceSpansAndSummariesMoveEveryContractField() {
        var configuration = new TcAiTraceToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(traces));
        // 초 뒤에 소수 9자리가 붙은 시각은 전화번호 모양과 겹치지만 버리지 않습니다.
        var started = Instant.parse("2026-12-24T00:00:10.123456789Z");
        when(traces.read(eq(TRACE), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(new TcAiTracePort.Span("span:1",
                "00f067aa0ba902b7", "00f067aa0ba902b8", "tc-gateway", "POST /x", started, 12L, "ERROR", "token=fake 실패")), List.of(), List.of()));
        var span = handle(configuration.tcAiTraceRead(), TcAiPublicTool.TRACE_READ, arguments(TcAiPublicTool.TRACE_READ)).items().getFirst();
        assertEquals(TcAiPublicTool.TRACE_READ.fields(), span.values().keySet());
        assertEquals("[마스킹] 실패", span.values().get("errorMessage"));
        assertEquals(started.toString(), span.values().get("startedAt"));
        assertEquals(started, span.time());

        when(traces.search(any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(new TcAiTracePort.Summary(
                "trace:1", TRACE, "tc-gateway", "POST", started, 3L, "OK")), List.of(), List.of()));
        var trace = handle(configuration.tcAiTraceSearch(), TcAiPublicTool.TRACE_SEARCH, arguments(TcAiPublicTool.TRACE_SEARCH)).items().getFirst();
        assertEquals(TcAiPublicTool.TRACE_SEARCH.fields(), trace.values().keySet());
        verify(traces).search(eq(new LinkedHashSet<>(List.of("tc-gateway"))), eq(FROM), eq(TO), any());
    }

    @Test
    void codeSnippetKeepsLinesAndMasksSecrets() {
        when(code.search(eq("Session"), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, List.of(new TcAiCodePort.Snippet("code:1",
                "nori-tc-gateway", "a/Session.java", "0123abcd", 3, 4, "int a = 1;\nString password = \"fake\";")), List.of(), List.of()));
        var tool = new TcAiCodeToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(code)).tcAiCodeSearch();
        var item = handle(tool, TcAiPublicTool.CODE_SEARCH, Map.of("symbol", "Session")).items().getFirst();
        assertEquals(Map.of("repository", "nori-tc-gateway", "path", "a/Session.java", "commit", "0123abcd", "startLine", 3,
                "endLine", 4, "snippet", "int a = 1;\nString [마스킹]\";"), item.values());
        assertNull(item.time());
    }

    @Test
    void fileLinesAndCandidatesMoveOnlyTheirOwnFields() {
        when(code.read(eq("Session.java#L3-L9"), any())).thenReturn(new TcAiSourceResult<>(Status.PARTIAL, List.of(
                new TcAiCodePort.FilePart("code:1:3", "nori-tc-gateway", "a/Session.java", "0123abcd", 4, 3, 4, "int a;\nString password = \"fake\";")),
                List.of("lineRange"), List.of()));
        when(code.read(eq("Session.java"), any())).thenReturn(new TcAiSourceResult<>(Status.PARTIAL, List.of(
                new TcAiCodePort.FilePart("code:1", "nori-tc-gateway", "a/Session.java", "0123abcd", 4, null, null, null),
                new TcAiCodePort.FilePart("code:2", "nori-tc-gateway", "b/Session.java", "0123abcd", 9, null, null, null)),
                List.of("ambiguousFile"), List.of()));
        when(code.read(eq("Session.java#L99"), any())).thenReturn(new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of("lineRange"), List.of()));
        var tool = new TcAiCodeToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(code)).tcAiCodeRead();
        var lines = handle(tool, TcAiPublicTool.CODE_READ, Map.of("file", "Session.java#L3-L9"));
        assertEquals(AiToolResult.Status.PARTIAL, lines.status());
        assertEquals(List.of("lineRange"), lines.missingFields());
        assertEquals(Map.of("repository", "nori-tc-gateway", "path", "a/Session.java", "commit", "0123abcd", "totalLines", 4, "startLine", 3,
                "endLine", 4, "snippet", "int a;\nString [마스킹]\";"), lines.items().getFirst().values());
        var candidates = handle(tool, TcAiPublicTool.CODE_READ, Map.of("file", "Session.java"));
        assertEquals(List.of("ambiguousFile"), candidates.missingFields());
        assertEquals(Map.of("repository", "nori-tc-gateway", "path", "b/Session.java", "commit", "0123abcd", "totalLines", 9),
                candidates.items().getLast().values());
        var beyond = handle(tool, TcAiPublicTool.CODE_READ, Map.of("file", "Session.java#L99"));
        var root = JSON.readTree(envelope(TcAiPublicTool.CODE_READ, beyond).body());
        assertEquals("EMPTY", root.get("status").asString());
        assertEquals("lineRange", root.at("/missingFields/0").asString());
        assertEquals(AiToolResult.Status.FAILED, handle(tool, TcAiPublicTool.CODE_READ, Map.of("file", "../Session.java")).status());
        verify(code, times(3)).read(any(), any());
    }

    @Test
    void searchWordsReachEachSourceWithTheTotal() {
        var entry = new TcAiLogPort.Entry("log:1", FROM, "tc-gateway", "WARN", "Session", "GW_X", null, null, "GW_X REDIS");
        var found = new TcAiSourceResult<>(Status.SUCCESS, List.of(entry), List.of(), List.of(), new Total(1, FROM, FROM));
        when(logs.searchErrors(any(), any(), any(), any(), any())).thenReturn(found);
        when(logs.searchService(any(), any(), any(), any(), any())).thenReturn(found);
        when(logs.searchEquipment(any(), any(), any(), any(), any())).thenReturn(found);
        for (var tool : List.of(TcAiPublicTool.LOG_SEARCH_ERRORS, TcAiPublicTool.LOG_SEARCH_SERVICE, TcAiPublicTool.LOG_SEARCH_EQUIPMENT)) {
            var result = search(tool, "REDIS\n연결 실패\n\"a\\b.*(");
            assertEquals(AiToolResult.Status.SUCCESS, result.status());
            assertEquals("summary", result.items().getFirst().ref());
            assertEquals(Map.of("service", "tc-gateway", "level", "WARN", "logger", "Session", "eventCode", "GW_X", "message", "GW_X REDIS",
                    "occurredAt", FROM.toString()), result.items().getLast().values());
        }
        var words = List.of("REDIS", "연결 실패", "\"a\\b.*(");
        var services = new LinkedHashSet<>(List.of("tc-gateway"));
        verify(logs).searchErrors(eq(services), eq(words), eq(FROM), eq(TO), any());
        verify(logs).searchService(eq(services), eq(words), eq(FROM), eq(TO), any());
        verify(logs).searchEquipment(eq("ETC_001"), eq(words), eq(FROM), eq(TO), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a", " REDIS", "REDIS ", "REDIS\u00a0", "RE\tDIS", "REDIS\r", "REDIS\n", "\nREDIS", "aa\n\nbb", "aa\nb",
            "aa\nbb\ncc\ndd", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void invalidWordsAreRejectedBeforeReading(String text) {
        for (var tool : List.of(TcAiPublicTool.LOG_SEARCH_ERRORS, TcAiPublicTool.LOG_SEARCH_SERVICE, TcAiPublicTool.LOG_SEARCH_EQUIPMENT)) {
            assertEquals(AiToolResult.Status.FAILED, search(tool, text).status());
        }
        assertEquals(AiToolResult.Status.FAILED, search(TcAiPublicTool.LOG_SEARCH_ERRORS, 12).status());
        verifyNoInteractions(logs);
    }

    @Test
    void longestWordsAreAccepted() {
        when(logs.searchErrors(any(), any(), any(), any(), any())).thenReturn(new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()));
        assertEquals(AiToolResult.Status.EMPTY, search(TcAiPublicTool.LOG_SEARCH_ERRORS, "😀".repeat(64) + "\n가나\na b").status());
    }

    private AiToolResult search(TcAiPublicTool tool, Object text) {
        var configuration = new TcAiLogToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), provider(logs));
        var input = new HashMap<>(arguments(tool));
        input.put("text", text);
        return handle(switch (tool) {
            case LOG_SEARCH_ERRORS -> configuration.tcAiLogSearchErrors();
            case LOG_SEARCH_SERVICE -> configuration.tcAiLogSearchService();
            default -> configuration.tcAiLogSearchEquipment();
        }, tool, input);
    }

    private AiToolResult log(Set<String> blocked, String service) {
        var tool = new TcAiLogToolConfiguration(new TcAiVisibleApprovals(blocked, null), provider(logs)).tcAiLogErrors();
        return handle(tool, TcAiPublicTool.LOG_ERRORS, Map.of("service", service, "from", FROM.toString(), "to", TO.toString()));
    }

    private static Map<String, Object> arguments(TcAiPublicTool tool) {
        var arguments = new HashMap<String, Object>();
        String name = tool.input().substring(0, tool.input().indexOf(':'));
        arguments.put(name, switch (tool.resourceKind()) {
            case EQUIPMENT, MODEL_BOUND -> "ETC_001";
            case LINE_SCOPE, EQUIPMENT_SCOPE -> "ALL";
            case SERVICE -> "tc-gateway";
            case TRACE -> TRACE;
            case SYMBOL -> "Session";
            case FILE -> "Session.java";
            case MODEL_NAME, NEW_MODEL_NAME -> "DEMO_MODEL";
            case ACTOR -> throw new IllegalArgumentException("인자가 없는 도구입니다.");
        });
        if (tool.input().contains("text:string")) arguments.put("text", "REDIS");
        if (tool.input().contains("from:instant")) {
            arguments.put("from", FROM.toString());
            arguments.put("to", TO.toString());
        }
        return arguments;
    }

    private static AiToolResult handle(AiToolRegistration registration, TcAiPublicTool tool, Map<String, Object> arguments) {
        return registration.handler().handle(new AiToolCall("TC", "job", tool.id(), "7", tool.permissions(), arguments, List.of(),
                Instant.now().plusSeconds(30), FROM));
    }

    private static AiToolEnvelopeAssembler.Response envelope(TcAiPublicTool tool, AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "job", tool.id()), FROM, result);
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T port) {
        Class<T> type = (Class<T>) port.getClass().getInterfaces()[0];
        return new StaticListableBeanFactory(Map.of("port", port)).getBeanProvider(type);
    }
}
