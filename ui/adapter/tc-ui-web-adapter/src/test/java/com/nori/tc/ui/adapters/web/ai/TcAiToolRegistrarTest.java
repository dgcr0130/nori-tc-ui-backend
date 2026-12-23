package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.api.AiToolResult.Status;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** 모든 도구가 함께 쓰는 필드 투영의 바깥 결과를 확인합니다. */
class TcAiToolRegistrarTest {
    private static final Instant TIME = Instant.parse("2026-12-24T00:00:00Z");

    @Test
    void ordinaryStringsAreDroppedWhenUnsafeButTextFieldsAreMasked() {
        var values = new HashMap<String, Object>(Map.of("eqpId", "ETC_001", "reasonCode", "token=fake", "reasonMessage", "a=b fake@example.com"));
        var result = project(TcAiPublicTool.QUARANTINE, Set.of(), item(values, TIME));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        var item = result.items().getFirst();
        assertEquals(Map.of("eqpId", "ETC_001", "reasonMessage", "a=b [마스킹]", "quarantinedAt", TIME.toString()), item.values());
        assertEquals(TIME, item.time());
    }

    /** 브로커의 mask_text가 바꾸지 않는 값입니다. */
    @ParameterizedTest
    @ValueSource(strings = {"LOT20261016001234", "a=b", "user@host", "password:", "token", "0212345678", "seq=2010123456789",
            "메시지 이름을 \"S1F1\"로", "a01012345678bcde", "{\"password\":\"\"}"})
    void valuesTheBrokerAcceptsAreShown(String value) {
        for (String accepted : List.of(value, "😀".repeat(256 - value.length()) + value)) {
            var result = project(TcAiPublicTool.QUARANTINE, Set.of(), item(Map.of("reasonCode", accepted), null));
            assertEquals(Status.SUCCESS, result.status());
            assertEquals(Map.of("reasonCode", accepted), result.items().getFirst().values());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"password: fake", "{\"token\":\"fake\"}", "Bearer fake", "fake@example.com", "010-1234-5678",
            "LOT_01012345678", "이름: 홍길동", "SENTINEL_x1", "첫 줄\n둘째 줄", "가\t나", "가\u0000나"})
    void otherValuesAreReportedAsMissing(String value) {
        var result = project(TcAiPublicTool.QUARANTINE, Set.of(), item(Map.of("eqpId", "ETC_001", "reasonCode", value), null));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertEquals(Map.of("eqpId", "ETC_001"), result.items().getFirst().values());
    }

    @Test
    void randomIdentifiersAndTheirRefsAreNeverDropped() {
        var random = new Random(20261224);
        var items = new ArrayList<AiToolItem>();
        for (int i = 0; i < 10_000; i++) {
            byte[] trace = new byte[16];
            byte[] commit = new byte[20];
            random.nextBytes(trace);
            random.nextBytes(commit);
            for (String id : List.of(HexFormat.of().formatHex(trace), HexFormat.of().formatHex(commit),
                    new UUID(random.nextLong(), random.nextLong()).toString())) {
                items.add(TcAiToolResults.item("row:" + id, Map.of("taskId", id), null));
            }
        }
        var result = project(TcAiPublicTool.REPAIR_TASKS, Set.of(), TcAiToolResults.of(Status.SUCCESS, items, List.of()));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(items, result.items());
    }

    /** 브로커는 참조가 가림 규칙에 걸리면 행을 통째로 버리되 행 지문 참조는 받습니다. */
    @Test
    void rowWithAMaskedRefIsReportedAsMissing() {
        var values = Map.<String, Object>of("eqpId", "ETC_001");
        var fingerprint = TcAiToolResults.item("LOT_01012345678:" + "0a".repeat(32), values, null);
        var masked = TcAiToolResults.item("ETC_001:demo-run:run-a01012345678", values, null);
        var result = project(TcAiPublicTool.QUARANTINE, Set.of(),
                TcAiToolResults.of(Status.SUCCESS, List.of(masked, fingerprint), List.of()));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertEquals(List.of(fingerprint), result.items());
    }

    @Test
    void maskedOrShortenedTextIsNotReportedAsMissing() {
        var result = project(TcAiPublicTool.QUARANTINE, Set.of(), item(Map.of("reasonMessage", "password=fake " + "가".repeat(3000)), null));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(), result.missingFields());
    }

    @Test
    void missingValuesHaveNoKeyAndUnknownKeysDoNotLeave() {
        var values = new HashMap<String, Object>();
        values.put("eqpId", "ETC_001");
        values.put("reasonCode", null);
        values.put("internalKey", 7);
        var result = project(TcAiPublicTool.QUARANTINE, Set.of(), item(values, null));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(Map.of("eqpId", "ETC_001"), result.items().getFirst().values());
    }

    @Test
    void listsDropUnsafeElementsAndReportTheElementLimit() {
        var ids = new ArrayList<Object>(IntStream.range(0, 100).mapToObj("ETC_%03d"::formatted).toList());
        ids.add(1, null);
        var values = Map.<String, Object>of("byUse", mapOf("state", "ENABLED", "count", 394, "eqpIds", ids));
        var complete = project(TcAiPublicTool.OVERVIEW, Set.of(), item(values, null));
        assertEquals(Status.SUCCESS, complete.status());
        assertEquals(100, eqpIds(complete).size());
        ids.add("ETC_100");
        var limited = project(TcAiPublicTool.OVERVIEW, Set.of(), item(values, null));
        assertEquals(Status.PARTIAL, limited.status());
        assertEquals(List.of("byUse.eqpIds.itemLimit"), limited.missingFields());
        assertEquals(100, eqpIds(limited).size());
        assertEquals("ETC_099", eqpIds(limited).getLast());
        ids.add(1, "e".repeat(257));
        ids.add(2, "password: fake");
        var unsafe = project(TcAiPublicTool.OVERVIEW, Set.of(), item(values, null));
        assertEquals(List.of("byUse.eqpIds.itemLimit", "publicProjection"), unsafe.missingFields());
        assertEquals("ETC_099", eqpIds(unsafe).getLast());
    }

    @Test
    void listWithoutAnySafeElementIsNotShownAsEmpty() {
        var unsafe = project(TcAiPublicTool.OPERATIONAL, Set.of(),
                item(Map.of("lotStatus", "ACTIVE", "activeWorks", List.of("token=fake")), null));
        assertEquals(Status.PARTIAL, unsafe.status());
        assertEquals(Map.of("lotStatus", "ACTIVE"), unsafe.items().getFirst().values());
        var empty = project(TcAiPublicTool.OPERATIONAL, Set.of(),
                item(Map.of("lotStatus", "UNKNOWN", "activeWorks", List.of()), null));
        assertEquals(Status.SUCCESS, empty.status());
        assertEquals(List.of(), empty.items().getFirst().values().get("activeWorks"));
    }

    @Test
    void partialReasonsAreKeptAndProjectionReasonIsAdded() {
        var original = new AiToolResult(Status.PARTIAL, List.of(item(Map.of("eqpId", "ETC_001", "reasonCode", "R"), TIME)),
                List.of("malformedRows"), List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
        assertEquals(List.of("malformedRows"), project(TcAiPublicTool.QUARANTINE, Set.of(), original).missingFields());
        var blocked = project(TcAiPublicTool.QUARANTINE, Set.of("quarantinedAt"), original);
        assertEquals(List.of("malformedRows", "publicProjection"), blocked.missingFields());
        assertNull(blocked.items().getFirst().time());
    }

    @Test
    void everyFieldBlockedIsDenied() {
        var result = project(TcAiPublicTool.QUARANTINE, TcAiPublicTool.QUARANTINE.fields(), item(Map.of("eqpId", "ETC_001"), TIME));
        assertEquals(Status.DENIED, result.status());
        assertEquals(List.of(), result.items());
    }

    /** 기존 도구는 원천 이름 같은 누락 사유를 밖에 내보내지 않습니다. */
    @Test
    void existingToolsHideTheirReasons() {
        var meta = new AiToolResult.RetentionMeta(List.of(), List.of());
        assertEquals(List.of("publicProjection"), TcAiToolResults.withoutReasons(new AiToolResult(Status.PARTIAL, List.of(),
                List.of("gateway", "completeness"), List.of(), meta)).missingFields());
        assertEquals(List.of(), TcAiToolResults.withoutReasons(new AiToolResult(Status.SOURCE_UNAVAILABLE, List.of(),
                List.of("gateway", "business"), List.of(), meta)).missingFields());
    }

    private static Map<String, Object> arguments(TcAiPublicTool tool) {
        return tool == TcAiPublicTool.OPERATIONAL ? Map.of("eqp", "ETC_001") : Map.of("scope", "ALL");
    }

    private static List<?> eqpIds(AiToolResult result) {
        return (List<?>) ((Map<?, ?>) result.items().getFirst().values().get("byUse")).get("eqpIds");
    }

    private static Map<String, Object> mapOf(Object... pairs) {
        var map = new HashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) map.put((String) pairs[i], pairs[i + 1]);
        return map;
    }

    private static AiToolItem item(Map<String, Object> values, Instant time) {
        return TcAiToolResults.item("row", values, time);
    }

    private static AiToolResult project(TcAiPublicTool tool, Set<String> blocked, AiToolItem item) {
        return project(tool, blocked, TcAiToolResults.of(Status.SUCCESS, List.of(item), List.of()));
    }

    private static AiToolResult project(TcAiPublicTool tool, Set<String> blocked, AiToolResult original) {
        return new TcAiToolRegistrar(new TcAiVisibleApprovals(blocked, null)).registered(tool, call -> original).handler()
                .handle(new AiToolCall("TC", "job", tool.id(), "7", tool.permissions(), arguments(tool), List.of(),
                        Instant.now().plusSeconds(30), TIME));
    }
}
