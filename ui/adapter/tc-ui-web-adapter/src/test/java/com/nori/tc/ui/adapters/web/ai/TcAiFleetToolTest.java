package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Entry;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Group;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Grouping;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort.Summary;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 설비 전체 현황 원천의 결과가 계약 필드·상태·순서로 나가는지 확인합니다. */
class TcAiFleetToolTest {
    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final TcAiFleetPort fleet = mock(TcAiFleetPort.class);

    @Test
    void everyContractFieldLeavesInSourceOrder() {
        answer(Status.SUCCESS, List.of(), summary(3), group(Grouping.CONNECTION, "OFFLINE", 1, "ETC_002"),
                group(Grouping.EQP_STATE, "RUN", 3, "ETC_001", "ETC_002", "ETC_003"),
                group(Grouping.INTERFACE, "SECS", 3, "ETC_001", "ETC_002", "ETC_003"),
                group(Grouping.USE, "DISABLED", 1, "ETC_003"));
        var result = call("ALL", Set.of());
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of(), result.missingFields());
        assertEquals(List.of(
                Map.of("total", Map.of("count", 3L, "lineCodes", List.of("A_LINE", "B_LINE"))),
                Map.of("byConnection", Map.of("state", "OFFLINE", "count", 1L, "eqpIds", List.of("ETC_002"))),
                Map.of("byEqpState", Map.of("state", "RUN", "count", 3L, "eqpIds", List.of("ETC_001", "ETC_002", "ETC_003"))),
                Map.of("byInterface", Map.of("state", "SECS", "count", 3L, "eqpIds", List.of("ETC_001", "ETC_002", "ETC_003"))),
                Map.of("byUse", Map.of("state", "DISABLED", "count", 1L, "eqpIds", List.of("ETC_003")))),
                result.items().stream().map(AiToolItem::values).toList());
        assertEquals("fleet:ALL:byConnection:OFFLINE:1", result.items().get(1).ref());
        assertTrue(result.items().stream().allMatch(item -> item.time() == null));
        var fields = new HashSet<String>();
        result.items().forEach(item -> item.values().forEach((name, value) ->
                ((Map<?, ?>) value).keySet().forEach(child -> fields.add(name + "." + child))));
        assertEquals(TcAiPublicTool.OVERVIEW.fields(), fields);
        verify(fleet).overview(eq("ALL"), any());
    }

    @Test
    void laterPieceHasNoCountAndAFullPieceIsNotCut() {
        var ids = IntStream.range(0, TcAiFleetPort.MAX_EQP_IDS).mapToObj("ETC_%03d"::formatted).toList();
        answer(Status.SUCCESS, List.of(), summary(101), new Group("fleet:ALL:byUse:ENABLED:1", Grouping.USE, "ENABLED", 101L, ids),
                new Group("fleet:ALL:byUse:ENABLED:2", Grouping.USE, "ENABLED", null, List.of("ETC_100")));
        var result = call("ALL", Set.of());
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(Map.of("byUse", Map.of("state", "ENABLED", "count", 101L, "eqpIds", ids)), result.items().get(1).values());
        assertEquals(Map.of("byUse", Map.of("state", "ENABLED", "eqpIds", List.of("ETC_100"))), result.items().get(2).values());
        assertEquals(200, envelope(result).http());
    }

    @Test
    void unreadGroupingIsNamedAndFailuresStayDistinct() {
        answer(Status.PARTIAL, List.of("byConnection"), summary(1), group(Grouping.USE, "ENABLED", 1, "ETC_001"));
        var root = JSON.readTree(envelope(call("A_LINE", Set.of())).body());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals(List.of("byConnection"), JSON.convertValue(root.get("missingFields"), List.class));
        assertEquals(1, root.at("/data/items/0/values/total/count").asInt());
        verify(fleet).overview(eq("A_LINE"), any());
        answer(Status.EMPTY, List.of());
        assertEquals(AiToolResult.Status.EMPTY, call("A_LINE", Set.of()).status());
        answer(Status.SOURCE_UNAVAILABLE, List.of());
        assertEquals(503, envelope(call("ALL", Set.of())).http());
        answer(Status.TIMEOUT, List.of());
        assertEquals(504, envelope(call("ALL", Set.of())).http());
    }

    @Test
    void badInputOrMissingPermissionReadsNothing() {
        assertEquals(AiToolResult.Status.FAILED, call(Map.of(), Set.of("EQP_READ"), Set.of()).status());
        assertEquals(AiToolResult.Status.FAILED, call(Map.of("scope", " "), Set.of("EQP_READ"), Set.of()).status());
        assertEquals(AiToolResult.Status.DENIED, call(Map.of("scope", "ALL"), Set.of("DLQ_READ"), Set.of()).status());
        verifyNoInteractions(fleet);
    }

    @Test
    void blockedFieldsAreReportedAsWithheld() {
        answer(Status.SUCCESS, List.of(), summary(1), group(Grouping.CONNECTION, "OFFLINE", 1, "ETC_001"));
        var result = call("ALL", Set.of("byConnection.eqpIds", "total.lineCodes"));
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertEquals(Map.of("total", Map.of("count", 1L)), result.items().getFirst().values());
        assertEquals(Map.of("byConnection", Map.of("state", "OFFLINE", "count", 1L)), result.items().getLast().values());
    }

    private static Summary summary(long count) {
        return new Summary("fleet:ALL:total", count, List.of("A_LINE", "B_LINE"));
    }

    private static Group group(Grouping grouping, String state, long count, String... ids) {
        return new Group("fleet:ALL:" + grouping.field() + ":" + state + ":1", grouping, state, count, List.of(ids));
    }

    private void answer(Status status, List<String> missing, Entry... entries) {
        when(fleet.overview(any(), any())).thenReturn(new TcAiSourceResult<>(status, List.of(entries), missing, List.of()));
    }

    private AiToolResult call(String scope, Set<String> blocked) {
        return call(Map.of("scope", scope), Set.of("EQP_READ"), blocked);
    }

    private AiToolResult call(Map<String, Object> arguments, Set<String> permissions, Set<String> blocked) {
        var tool = new TcAiFleetToolConfiguration(new TcAiVisibleApprovals(blocked, null),
                new StaticListableBeanFactory(Map.of("port", fleet)).getBeanProvider(TcAiFleetPort.class)).tcAiEqpOverview();
        return tool.handler().handle(new AiToolCall("TC", "job", tool.toolId(), "7", permissions, arguments, List.of(),
                Instant.now().plusSeconds(30), NOW));
    }

    private static AiToolEnvelopeAssembler.Response envelope(AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "job", "tc.eqp.overview"), NOW, result);
    }
}
