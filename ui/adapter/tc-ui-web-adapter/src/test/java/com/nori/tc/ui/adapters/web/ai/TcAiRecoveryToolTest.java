package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.Quarantine;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort.RepairTask;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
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

/** 격리와 복구 작업이 계약 필드·상태로 나가고 비밀과 막힌 필드가 빠지는지 확인합니다. */
class TcAiRecoveryToolTest {
    private static final Instant TIME = Instant.parse("2026-12-24T01:02:03.456Z");
    private final TcAiRecoveryPort recovery = mock(TcAiRecoveryPort.class);

    @Test
    void quarantineMovesEveryFieldAndMasksTheReason() {
        when(recovery.quarantines(eq("ALL"), any())).thenReturn(success(
                new Quarantine("quarantine:ETC_001:1", "ETC_001", "POLLING_TIMEOUT", "token=fake 응답 없음", TIME)));
        var result = handle(quarantine(Set.of()), TcAiPublicTool.QUARANTINE, "ALL");
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of(new AiToolItem("quarantine:ETC_001:1", "승인된 업무 자료", Map.of("eqpId", "ETC_001",
                "reasonCode", "POLLING_TIMEOUT", "reasonMessage", "[마스킹] 응답 없음", "quarantinedAt", TIME.toString()), TIME)),
                result.items());
    }

    @Test
    void repairTaskMovesEveryFieldAndMasksTheError() {
        when(recovery.repairTasks(eq("CLN_003"), any())).thenReturn(success(repairTask("COMPENSATION_TIMEOUT", "password=fake 시간 초과")));
        var result = handle(repairTasks(Set.of()), TcAiPublicTool.REPAIR_TASKS, "CLN_003");
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of(new AiToolItem("repairTask:1", "승인된 업무 자료", Map.of("taskId", "CLN_003:EQP_CREATE:DB_DELETE",
                "eqpId", "CLN_003", "commandType", "EQP_CREATE", "repairAction", "DB_DELETE", "errorCode", "COMPENSATION_TIMEOUT",
                "errorMessage", "[마스킹] 시간 초과", "createdAt", TIME.toString()), TIME)), result.items());
    }

    @Test
    void absentErrorHasNoKey() {
        when(recovery.repairTasks(any(), any())).thenReturn(success(repairTask(null, null)));
        var result = handle(repairTasks(Set.of()), TcAiPublicTool.REPAIR_TASKS, "ALL");
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(Set.of("taskId", "eqpId", "commandType", "repairAction", "createdAt"), result.items().getFirst().values().keySet());
    }

    @Test
    void blockedFieldsAreLeftOutAndReported() {
        when(recovery.quarantines(any(), any())).thenReturn(success(new Quarantine("quarantine:ETC_001:1", "ETC_001", "R", "본문", TIME)));
        when(recovery.repairTasks(any(), any())).thenReturn(success(repairTask("E", "본문")));
        var quarantine = handle(quarantine(Set.of("reasonMessage", "quarantinedAt")), TcAiPublicTool.QUARANTINE, "ALL");
        assertEquals(AiToolResult.Status.PARTIAL, quarantine.status());
        assertEquals(List.of("publicProjection"), quarantine.missingFields());
        assertEquals(Map.of("eqpId", "ETC_001", "reasonCode", "R"), quarantine.items().getFirst().values());
        assertNull(quarantine.items().getFirst().time());
        var repair = handle(repairTasks(Set.of("errorMessage")), TcAiPublicTool.REPAIR_TASKS, "ALL");
        assertEquals(AiToolResult.Status.PARTIAL, repair.status());
        assertFalse(repair.items().getFirst().values().containsKey("errorMessage"));
    }

    @Test
    void sourceStatusesReachTheCaller() {
        when(recovery.quarantines(any(), any())).thenReturn(without(Status.EMPTY))
                .thenReturn(without(Status.SOURCE_UNAVAILABLE)).thenReturn(without(Status.TIMEOUT));
        when(recovery.repairTasks(any(), any())).thenReturn(new TcAiSourceResult<>(Status.PARTIAL, List.of(repairTask(null, null)),
                List.of(TcAiRecoveryPort.MALFORMED_ROWS), List.of()));
        var tool = quarantine(Set.of());
        assertEquals(List.of("EMPTY", "SOURCE_UNAVAILABLE", "TIMEOUT"), IntStream.range(0, 3)
                .mapToObj(i -> handle(tool, TcAiPublicTool.QUARANTINE, "ALL").status().name()).toList());
        var partial = handle(repairTasks(Set.of()), TcAiPublicTool.REPAIR_TASKS, "ALL");
        assertEquals(AiToolResult.Status.PARTIAL, partial.status());
        assertEquals(List.of("malformedRows"), partial.missingFields());
        assertEquals(1, partial.items().size());
    }

    @Test
    void moreThanOneHundredQuarantinesKeepTheNewestAndSayTheyWereCut() {
        var rows = IntStream.range(0, 120).mapToObj(i -> new Quarantine("quarantine:" + i, "ETC_" + i, "R", null, TIME.minusSeconds(i))).toList();
        when(recovery.quarantines(any(), any())).thenReturn(new TcAiSourceResult<>(Status.SUCCESS, rows, List.of(), List.of()));
        var result = handle(quarantine(Set.of()), TcAiPublicTool.QUARANTINE, "ALL");
        var response = new AiToolEnvelopeAssembler().assemble(
                new AiToolEnvelopeAssembler.Identity("1", "TC", "job", TcAiPublicTool.QUARANTINE.id()), TIME, result);
        var root = JsonMapper.builder().build().readTree(response.body());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals("truncatedItems", root.at("/missingFields/0").asString());
        assertEquals(100, root.at("/data/items").size());
        assertEquals("quarantine:0", root.at("/data/items/0/ref").asString());
    }

    @Test
    void missingPermissionOrMalformedInputNeverReadsTheSource() {
        for (var tool : List.of(quarantine(Set.of()), repairTasks(Set.of()))) {
            assertEquals(AiToolResult.Status.DENIED, tool.handler().handle(call(tool.toolId(), Set.of("EQP_READ"), Map.of("scope", "ALL"))).status());
            for (Map<String, Object> input : List.of(Map.<String, Object>of(), Map.<String, Object>of("scope", " "),
                    Map.<String, Object>of("eqp", "ETC_001"), Map.<String, Object>of("scope", 1))) {
                assertEquals(AiToolResult.Status.FAILED, tool.handler().handle(call(tool.toolId(), Set.of("DLQ_READ"), input)).status());
            }
        }
        verifyNoInteractions(recovery);
    }

    private static RepairTask repairTask(String code, String message) {
        return new RepairTask("repairTask:1", "CLN_003:EQP_CREATE:DB_DELETE", "CLN_003", "EQP_CREATE", "DB_DELETE", code, message, TIME);
    }

    private static <T extends TcAiSourceItem> TcAiSourceResult<T> success(T row) {
        return new TcAiSourceResult<>(Status.SUCCESS, List.of(row), List.of(), List.of());
    }

    private static TcAiSourceResult<Quarantine> without(Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }

    private AiToolRegistration quarantine(Set<String> blocked) { return configuration(blocked).tcAiEqpQuarantine(); }

    private AiToolRegistration repairTasks(Set<String> blocked) { return configuration(blocked).tcAiEqpRepairTasks(); }

    private TcAiRecoveryToolConfiguration configuration(Set<String> blocked) {
        return new TcAiRecoveryToolConfiguration(new TcAiVisibleApprovals(blocked, null),
                new StaticListableBeanFactory(Map.of("port", recovery)).getBeanProvider(TcAiRecoveryPort.class));
    }

    private static AiToolResult handle(AiToolRegistration tool, TcAiPublicTool contract, String scope) {
        return tool.handler().handle(call(contract.id(), contract.permissions(), Map.of("scope", scope)));
    }

    private static AiToolCall call(String toolId, Set<String> permissions, Map<String, Object> arguments) {
        return new AiToolCall("TC", "job", toolId, "7", permissions, arguments, List.of(), Instant.now().plusSeconds(30), TIME);
    }
}
