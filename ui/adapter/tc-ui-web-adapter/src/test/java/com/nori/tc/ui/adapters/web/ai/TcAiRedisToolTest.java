package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.*;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Redis 처리기의 입력 검증과, 원천 사실이 공개 투영(계약 필드·공개 ref·시각)으로 나가는 결과를 확인합니다. */
class TcAiRedisToolTest {
    private static final Instant FROM = Instant.parse("2026-11-23T00:00:00Z");
    private static final Instant TO = FROM.plusSeconds(10);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String APPROVED = "승인된 업무 자료";
    private final TcAiReadPort.RedisReads redis = mock(TcAiReadPort.RedisReads.class);
    private final TcAiMessageToolConfiguration tools = new TcAiMessageToolConfiguration(
            new TcAiReadService(mock(TcAiReadPort.class), redis), new TcAiVisibleApprovals(Set.of(), null));

    @BeforeEach
    void emptySources() {
        for (Source source : Source.values()) {
            when(redis.readDlq(eq(source), any())).thenReturn(List.of());
            when(redis.readCommLogs(eq(source), anyString(), any(), any(), any())).thenReturn(List.of());
        }
    }

    @Test
    void dlqProjectsContractFieldsWithPublicRefsAndEntryTime() {
        var g = new GatewayEntry("g", "EQP", null, "SECS", null, "stage", "code", null,
                FROM.toEpochMilli(), null, 123, 456, Map.of("tag", "값"), null);
        var b = new BusinessEntry("b", "UI_BACKEND", null, null, null, FROM.toEpochMilli(), null,
                3, 4L, "EQP", null, "S3F17", null, null, null, 30L);
        var gateway = new DlqFact(Source.GATEWAY, "g-key", 2, g);
        var business = new DlqFact(Source.BUSINESS, "b-key", 7, b);
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(gateway));
        when(redis.readDlq(eq(Source.BUSINESS), any())).thenReturn(List.of(business));
        var result = dlq(period());
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("completeness"), result.missingFields());
        assertEquals(List.of(gateway.publicRef(), business.publicRef()), result.items().stream().map(AiToolItem::ref).toList());
        var first = result.items().getFirst();
        assertEquals(FROM, first.time());
        assertEquals(APPROVED, first.text());
        assertEquals(Map.of("source", "gateway", "entry", Map.of("occurredAt", FROM.toString(), "stage", "stage", "reasonCode", "code")),
                first.values());
        var second = result.items().getLast();
        assertEquals(FROM, second.time());
        assertEquals(Map.of("source", "business", "entry", Map.of("occurredAt", FROM.toString(), "messageName", "S3F17")), second.values());
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain("g-key", "b-key", "UI_BACKEND", "값", "dlqId");
        var gatewayText = TcAiToolValues.timedItem(gateway.publicRef(), TcAiToolValues.DLQ_TITLE, Map.of(),
                TcAiToolValues.dlq(gateway), FROM).text();
        assertThat(gatewayText.lines().toList()).contains(
                "내용 > 추적 ID(traceId): 미등록", "내용 > 소켓 유형(socketType): 미등록",
                "내용 > 실패 사유 메시지(reasonMessage): 미등록", "내용 > 원문 참조 키(payloadRefKey): 미등록",
                "내용 > 보존 시간 초(ttlSeconds): 미등록");
        var businessText = TcAiToolValues.timedItem(business.publicRef(), TcAiToolValues.DLQ_TITLE, Map.of(),
                TcAiToolValues.dlq(business), FROM).text();
        assertThat(businessText.lines().toList()).contains("내용 > Kafka 토픽(topic): 미등록", "내용 > 태그(tags): 미등록");
        assertEquals(200, envelope("tc.dlq.list", result).http());
    }

    @Test
    void communicationProjectsOnlyRowsWithPublicIdentityAndKeepsUnverifiedPeriodEvenWhenEmpty() {
        var gatewayLog = new CommLogFact(Source.GATEWAY, "tc:gateway:comm-log:EQP", 0,
                FROM.toEpochMilli(), null, "S3F17", "<S3F17 본문>", "comm:gateway:fixture");
        when(redis.readCommLogs(eq(Source.GATEWAY), anyString(), any(), any(), any())).thenReturn(List.of(gatewayLog));
        when(redis.readCommLogs(eq(Source.BUSINESS), anyString(), any(), any(), any())).thenReturn(List.of(
                new CommLogFact(Source.BUSINESS, "tc:business:comm-log:EQP", 0, FROM.toEpochMilli(), "RECV", "S6F11")));
        var result = logs(period());
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertEquals("comm:gateway:fixture", item.ref());
            assertEquals(FROM, item.time());
            assertEquals(APPROVED, item.text());
            assertEquals(Map.of("source", "gateway", "occurredAt", "2026-11-23T00:00:00Z", "messageName", "S3F17",
                    "payload", "<S3F17 본문>"), item.values());
        });
        // 식별할 수 없어 뺀 Business 행은 누락으로 알립니다.
        assertEquals(List.of("unidentifiedRows", "completeness"), result.missingFields());
        assertEquals(List.of(new AiToolResult.TimeRange(FROM, FROM.plusMillis(1))), result.retentionMeta().missingRanges());
        var item = TcAiToolValues.timedItem(gatewayLog.publicRef(), TcAiToolValues.COMM_LOG_TITLE,
                TcAiToolValues.conditions(period()), TcAiToolValues.commLog(gatewayLog), FROM);
        assertEquals(FROM, item.time());
        assertEquals(String.join("\n",
                "[통신 로그]",
                "조회 조건 > 설비(eqp): EQP",
                "조회 조건 > 시작 시각(from): 2026-11-23T00:00:00Z",
                "조회 조건 > 종료 시각(to): 2026-11-23T00:00:10Z",
                "출처(source): gateway",
                "발생 시각(occurredAt): 2026-11-23T00:00:00Z",
                "송수신 방향(direction): 미등록",
                "메시지 이름(messageName): S3F17",
                "통신 본문(payload): <S3F17 본문>"), item.text());
        assertEquals("{\"source\":\"gateway\",\"occurredAt\":\"2026-11-23T00:00:00Z\",\"direction\":null,\"messageName\":\"S3F17\",\"payload\":\"<S3F17 본문>\"}",
                JSON.writeValueAsString(item.values()));
        assertEquals(List.of(AiToolResult.Warning.RETENTION_UNVERIFIED), result.warnings());
        assertEquals(List.of(new AiToolResult.TimeRange(FROM, TO)), result.retentionMeta().unverifiedRanges());
        assertEquals(200, envelope("tc.commLogs.search", result).http());
        when(redis.readCommLogs(eq(Source.GATEWAY), anyString(), any(), any(), any())).thenReturn(List.of());
        when(redis.readCommLogs(eq(Source.BUSINESS), anyString(), any(), any(), any())).thenReturn(List.of());
        var empty = logs(period());
        assertEquals(AiToolResult.Status.PARTIAL, empty.status());
        assertTrue(empty.items().isEmpty());
        assertEquals(new AiToolResult.RetentionMeta(List.of(), List.of(new AiToolResult.TimeRange(FROM, TO))), empty.retentionMeta());
        assertEquals(List.of(AiToolResult.Warning.RETENTION_UNVERIFIED), empty.warnings());
    }

    @Test
    void confirmedPeriodPutsTheSummaryFirstAndConfirmsZero() {
        retained(FROM);
        for (AiToolResult empty : List.of(logs(period()), dlq(period()))) {
            assertEquals(TcAiToolResults.of(AiToolResult.Status.EMPTY, List.of(), List.of()), empty);
        }
        when(redis.readCommLogs(eq(Source.BUSINESS), anyString(), any(), any(), any())).thenReturn(List.of(
                log(FROM.plusSeconds(4), 0), log(FROM.plusSeconds(1), 1)));
        var logs = logs(period());
        assertEquals(AiToolResult.Status.SUCCESS, logs.status());
        assertEquals(List.of(), logs.warnings());
        assertEquals(3, logs.items().size());
        assertSummary(logs.items().getFirst(), 2, FROM.plusSeconds(1), FROM.plusSeconds(4));
        assertEquals("business", logs.items().get(1).values().get("source"));
        assertEquals(200, envelope("tc.commLogs.search", logs).http());
    }

    @Test
    void moreThanAHundredDeadLettersKeepAnExactSummaryAndReadableReasons() {
        retained(FROM);
        when(redis.readDlq(eq(Source.BUSINESS), any())).thenReturn(java.util.stream.IntStream.range(0, 150).mapToObj(i ->
                new DlqFact(Source.BUSINESS, "key-" + i, i, new BusinessEntry("id-" + i, "UI_BACKEND", "PUBLISH", "TIMEOUT",
                        "응답 시간 초과\n두 번째 줄", FROM.plusMillis(i).toEpochMilli(), null, null, null, "EQP", null, "S6F11",
                        "0af7651916cd43dd8448eb211c80319c", null, null, null))).toList());
        var result = dlq(period());
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertSummary(result.items().getFirst(), 150, FROM, FROM.plusMillis(149));
        var entry = JSON.valueToTree(result.items().get(1).values()).get("entry");
        assertEquals("S6F11", entry.get("messageName").asString());
        assertThat(entry.get("reasonMessage").asString()).contains("응답 시간 초과", "두 번째 줄");
        assertEquals("0af7651916cd43dd8448eb211c80319c", entry.get("traceId").asString());
        var body = JSON.readTree(envelope("tc.dlq.list", result).body());
        assertEquals("PARTIAL", body.get("status").asString());
        assertEquals(100, body.at("/data/items").size());
        assertEquals(150, body.at("/data/items/0/values/total/count").asInt());
        assertEquals(List.of("truncatedItems"), JSON.convertValue(body.get("missingFields"), List.class));
    }

    @Test
    void retentionGapIsReportedWithoutASummaryAndOutsidePeriodIsOutOfRetention() {
        retained(FROM.plusSeconds(3));
        when(redis.readCommLogs(eq(Source.GATEWAY), anyString(), any(), any(), any())).thenReturn(List.of(log(FROM.plusSeconds(4), 0)));
        var partial = logs(period());
        assertEquals(AiToolResult.Status.PARTIAL, partial.status());
        assertEquals(List.of("retention"), partial.missingFields());
        assertEquals(List.of(), partial.warnings());
        assertEquals(new AiToolResult.RetentionMeta(List.of(new AiToolResult.TimeRange(FROM, FROM.plusSeconds(3))), List.of()), partial.retentionMeta());
        assertEquals(1, partial.items().size());
        assertNull(partial.items().getFirst().values().get("total"));
        retained(TO);
        var outside = dlq(period());
        assertEquals(AiToolResult.Status.OUT_OF_RETENTION, outside.status());
        assertEquals(200, envelope("tc.dlq.list", outside).http());
    }

    /** 브로커는 계약 필드의 이름이나 마지막 이름과 같은 사유를 보면 그 필드 값을 버립니다. */
    @Test
    void reasonsNeverMatchAContractFieldName() {
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenThrow(new SourceReadException(new IllegalStateException()));
        when(redis.readDlq(eq(Source.BUSINESS), any())).thenReturn(List.of(
                new DlqFact(Source.BUSINESS, "a", 0, new BusinessEntry("a", null, null, null, null, 0, null, null, null, "EQP", null, null, null, null, null, null)),
                new DlqFact(Source.BUSINESS, "b", 1, new BusinessEntry("b", null, null, null, null, 0, null, null, null, null, null, null, null, null, null, null)),
                new DlqFact(Source.BUSINESS, "c", 2, new BusinessEntry(null, null, null, null, null, FROM.toEpochMilli(), null, null, null, "EQP", null, null, null, null, null, null))));
        var missing = dlq(period()).missingFields();
        assertEquals(List.of("gateway", "eqpId", "unknownOccurredAt", "unidentifiedRows", "completeness"), missing);
        for (var tool : List.of(com.nori.tc.ui.core.port.db.TcAiPublicTool.DLQ, com.nori.tc.ui.core.port.db.TcAiPublicTool.COMM_LOG)) {
            for (String field : tool.fields()) {
                assertThat(List.of("gateway", "business", "eqpId", "unknownOccurredAt", "unidentifiedRows", "retention",
                        "completeness", "itemLimit")).doesNotContain(field, field.substring(field.lastIndexOf('.') + 1));
            }
        }
    }

    private void retained(Instant from) {
        var policy = new RetentionPolicy(24 * 365 * 20, 5000, from, 0, from);
        for (Source source : Source.values()) {
            when(redis.readRetentionPolicy(eq(source), any())).thenReturn(Optional.of(policy));
            when(redis.readCommLogRetention(eq(source), anyString(), any())).thenReturn(Optional.of(new CommLogRetention(policy, null)));
        }
    }

    private static CommLogFact log(Instant time, int order) {
        return new CommLogFact(Source.BUSINESS, "key", order, time.toEpochMilli(), "SEND", "TRACK_IN", "{}", "comm:business:row" + order);
    }

    private static void assertSummary(AiToolItem item, long count, Instant first, Instant last) {
        assertEquals("summary", item.ref());
        assertNull(item.time());
        assertEquals(Map.of("total", Map.of("count", count, "firstAt", first.toString(), "lastAt", last.toString())), item.values());
    }

    @ParameterizedTest
    @MethodSource("invalidInputs")
    void invalidOptionalInputBecomes400WithoutReads(Map<String, Object> input) {
        clearInvocations(redis);
        var response = envelope("tc.dlq.list", dlq(input));
        assertEquals(400, response.http());
        assertEquals("INPUT_INVALID", JSON.readTree(response.body()).get("errorCode").asString());
        verifyNoInteractions(redis);
    }

    static Stream<Map<String, Object>> invalidInputs() {
        return Stream.of(Map.of("unknown", "v"), Map.of("eqp", 1), Map.of("eqp", " "), Map.of("eqp", "😀".repeat(65)),
                Map.of("from", FROM.toString()), Map.of("to", TO.toString()),
                Map.of("from", TO.toString(), "to", FROM.toString()), Map.of("from", FROM.toString(), "to", FROM.toString()),
                Map.of("from", 1, "to", TO.toString()), Map.of("from", true, "to", TO.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-11-23T00:00:00+00:00", "2026-11-23T09:00:00+09:00", "2026-11-23T00:00Z",
            "2026-11-23t00:00:00z", "2026-11-23T00:00:00", "2026-13-23T00:00:00Z", "2026-11-23T24:00:00Z", "no-time"})
    void rejectsNonUtcOrMissingSeconds(String time) {
        assertEquals(AiToolResult.Status.FAILED, dlq(Map.of("eqp", "EQP", "from", time, "to", TO.toString())).status());
        assertEquals(AiToolResult.Status.FAILED, logs(Map.of("eqp", "EQP", "from", time, "to", TO.toString())).status());
    }

    @Test
    void instantParseAcceptsOffsetsSoExplicitUtcValidationIsNecessary() {
        assertEquals(FROM, Instant.parse("2026-11-23T09:00:00+09:00"));
    }

    @Test
    void explicitOptionalNullIsOmittedButEachRequiredNullIsRejected() {
        assertEquals(AiToolResult.Status.PARTIAL, dlq(unboundedPeriod("EQP")).status());
        assertEquals(AiToolResult.Status.FAILED, dlq(unboundedPeriod(null)).status());
        for (String key : List.of("eqp", "from", "to")) {
            Map<String, Object> input = new HashMap<>(period());
            input.put(key, null);
            assertEquals(AiToolResult.Status.FAILED, logs(input).status());
            input.remove(key);
            assertEquals(AiToolResult.Status.FAILED, logs(input).status());
        }
    }

    @Test
    void unknownDlqTimeRemainsRawAndHasNoInventedTime() {
        when(redis.readDlq(eq(Source.GATEWAY), any())).thenReturn(List.of(new DlqFact(Source.GATEWAY, "key", 0,
                new GatewayEntry("id", "EQP", null, null, null, null, null, null, -1L, null, 0, 0, null, null))));
        var result = dlq(unboundedPeriod("😀".repeat(64)));
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertTrue(result.items().isEmpty());
        var item = dlq(unboundedPeriod("EQP")).items().getFirst();
        assertNull(item.time());
        assertEquals(-1L, JSON.valueToTree(item.values()).at("/entry/occurredAt").asLong());
        assertEquals(400, envelope("tc.dlq.list", dlq(Map.of("eqp", "EQP", "from", FROM.toString(),
                "to", "2026-11-23T00:00:10+00:00"))).http());
    }

    @Test
    void allSourceFailuresProduce503WithNoWarningsOrDataAndDeadlineProduces504() {
        for (Source source : Source.values()) {
            when(redis.readDlq(eq(source), any())).thenThrow(new SourceReadException(new IllegalStateException()));
            when(redis.readCommLogs(eq(source), anyString(), any(), any(), any()))
                    .thenThrow(new SourceReadException(new IllegalStateException()));
        }
        for (AiToolResult failure : List.of(dlq(period()), logs(period()))) {
            var response = envelope("tc.dlq.list", failure);
            assertEquals(503, response.http());
            var tree = JSON.readTree(response.body());
            assertTrue(tree.get("data").isNull());
            assertEquals(0, tree.get("warnings").size());
        }
        var timeout = tools.tcAiDlqList().handler().handle(call("tc.dlq.list", period(), Instant.EPOCH));
        assertEquals(504, envelope("tc.dlq.list", timeout).http());
    }

    private AiToolResult dlq(Map<String, Object> input) {
        return tools.tcAiDlqList().handler().handle(call("tc.dlq.list", input, Instant.now().plusSeconds(30)));
    }
    private AiToolResult logs(Map<String, Object> input) {
        return tools.tcAiCommLogsSearch().handler().handle(call("tc.commLogs.search", input, Instant.now().plusSeconds(30)));
    }
    private static Map<String, Object> period() { return Map.of("eqp", "EQP", "from", FROM.toString(), "to", TO.toString()); }
    private static Map<String, Object> unboundedPeriod(String eqp) {
        Map<String, Object> input = new HashMap<>();
        input.put("eqp", eqp); input.put("from", null); input.put("to", null);
        return input;
    }
    private static AiToolCall call(String id, Map<String, Object> input, Instant deadline) {
        return new AiToolCall("TC", "job", id, "7", Set.of("DLQ_READ", "COMM_LOG_READ"), input, List.of(), deadline, FROM);
    }
    private static AiToolEnvelopeAssembler.Response envelope(String id, AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "job", id), FROM, result);
    }
}
