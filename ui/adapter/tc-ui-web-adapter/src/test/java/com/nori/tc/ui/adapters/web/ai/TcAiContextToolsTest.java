package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.adapters.web.simulator.*;
import com.nori.tc.ui.core.port.db.*;
import com.nori.tc.ui.core.service.ModelFlowQueryService;
import com.nori.tc.ui.domain.auth.*;
import com.nori.tc.ui.domain.common.model.UiDcopCollectionRule;
import com.nori.tc.ui.domain.eqp.UiEqp;
import com.nori.tc.ui.domain.model.*;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** AI 도구와 기존 DB/Flow/데모 생산자의 실제 계약 경계를 대조합니다. 실사용자 자료가 아닙니다. */
class TcAiContextToolsTest {
    private final UserPort users = mock(UserPort.class);
    private final PermissionPort permissions = mock(PermissionPort.class);
    private final UiApiPermissionPort catalog=mock(UiApiPermissionPort.class);
    private final EqpQueryPort equipment = mock(EqpQueryPort.class);
    private final TcAiApprovalPort approvals = mock(TcAiApprovalPort.class);
    private final ModelFlowQueryPort flowPort = mock(ModelFlowQueryPort.class);
    private final ModelFlowQueryService flows = new ModelFlowQueryService(flowPort);
    private final LiveMapSimulatorRunFacade simulator = mock(LiveMapSimulatorRunFacade.class);
    private static final Instant AT = Instant.parse("2026-11-26T05:00:00Z");

    private static void preserve(String name, AiToolResult result) {
        String directory = System.getenv("TC_AI_STAGE5_EVIDENCE");
        if (directory == null || directory.isBlank()) return;
        try {
            var path = java.nio.file.Path.of(directory);
            java.nio.file.Files.createDirectories(path);
            java.nio.file.Files.writeString(path.resolve(name + ".json"), tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(result),
                    java.nio.file.StandardOpenOption.CREATE_NEW);
        } catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private AiToolCall call(String tool, String actor, Map<String, Object> args) {
        return new AiToolCall("TC", "stage5-fixture", tool, actor, Set.of("EQP_READ", "MODEL_READ"), args,
                List.of(), AT.plusSeconds(60), AT);
    }
    private void active(long id, Set<String> codes) {
        when(users.findByUserPk(id)).thenReturn(Optional.of(new UiUserAccount(id, "fixture", "fixture", "fixture-hash", UiUserStatus.ACTIVE, null)));
        when(permissions.findPermissionCodesByUserPk(id)).thenReturn(codes);
    }
    private AiToolResult own(String actor, Map<String, Object> args) {
        return TcAiContextTools.permissions(call("tc.auth.myPermissions", actor, args), users, permissions, catalog);
    }
    private AiToolResult flow() {
        return TcAiContextTools.flows(call("tc.model.flows", "7", Map.of("eqp", "ETC_001")), equipment, flows, approvals);
    }
    private void linked(long version) {
        var eqp = mock(UiEqp.class); when(eqp.modelVersionKey()).thenReturn(version);
        when(equipment.findByEqpId("ETC_001")).thenReturn(Optional.of(eqp));
    }

    @Test void currentActorFullPermissionsDifferFromDelegationAndCanBeRevokedOrEmpty() {
        active(7, Set.of("MODEL_WRITE", "EQP_READ")); active(8, Set.of("MODEL_READ"));
        when(catalog.findAllActiveApiPermissions()).thenReturn(List.of(
                definition(1,"EQP_READ","설비 조회","/api/eqp","GET"),definition(2,"MODEL_WRITE","모델 등록·수정·삭제","/api/model","POST,PUT,DELETE")));
        var a = own("7", Map.of()); var b = own("8", Map.of());
        assertEquals(List.of("EQP_READ", "MODEL_WRITE"), a.items().getFirst().values().get("permissionCodes"));
        assertEquals(List.of("MODEL_READ"), b.items().getFirst().values().get("permissionCodes"));
        assertEquals("7", a.items().getFirst().values().get("subject"));
        assertEquals(AT.toString(), a.items().getFirst().values().get("observedAt"));
        // 모든 코드의 API 정의가 있으면 완전한 결과이고, 정의가 없는 코드만 누락으로 남습니다.
        assertEquals(AiToolResult.Status.SUCCESS, a.status()); assertEquals(List.of(), a.missingFields());
        assertEquals(AiToolResult.Status.PARTIAL, b.status()); assertEquals(List.of("permissionDefinition:MODEL_READ"), b.missingFields());
        when(permissions.findPermissionCodesByUserPk(7)).thenReturn(Set.of());
        var empty = own("7", Map.of());
        assertEquals(List.of(), empty.items().getFirst().values().get("permissionCodes"));
        assertEquals(AiToolResult.Status.SUCCESS, empty.status());
        assertFalse(empty.missingFields().contains("sessionValidityAtObservation"));
        assertTrue(empty.items().getFirst().text().contains("원래 세션 유효성 재확인 불가"));
        preserve("own-permissions", a);
        preserve("empty-permissions", empty);
    }
    private static com.nori.tc.ui.domain.useradmin.UiPermission definition(long id,String code,String description,String resource,String method) {
        return new com.nori.tc.ui.domain.useradmin.UiPermission(id,code,description,
                com.nori.tc.ui.domain.common.user.UiPermissionResourceType.API,com.nori.tc.ui.domain.common.user.UiPermissionMatchType.PREFIX,
                resource,method,description,true,null,null,null,null);
    }

    @Test void foreignIdentityArgumentsAndInvalidActorsCannotSelectAUser() {
        for (var args : List.of(Map.<String,Object>of("subject", "8"), Map.<String,Object>of("username", "other"))) {
            assertEquals(AiToolResult.Status.FAILED, own("7", args).status());
        }
        for (String actor : List.of("other", "0", "-7", "999999999999999999999999")) assertEquals(AiToolResult.Status.DENIED, own(actor, Map.of()).status());
        verifyNoInteractions(users, permissions);
    }

    @Test void missingAndInactiveUsersAreNotEmptyPermissionSuccessAndStorageFailurePropagates() {
        assertEquals(AiToolResult.Status.DENIED, own("7", Map.of()).status());
        when(users.findByUserPk(7)).thenReturn(Optional.of(new UiUserAccount(7, "fixture", "fixture", "fixture-hash", UiUserStatus.DISABLED, null)));
        assertEquals(AiToolResult.Status.DENIED, own("7", Map.of()).status());
        active(7, Set.of()); when(permissions.findPermissionCodesByUserPk(7)).thenThrow(new IllegalStateException("fixture unavailable"));
        assertThrows(IllegalStateException.class, () -> own("7", Map.of()));
    }

    @Test void actualFlowServiceOnlyReadsAndProjectsApprovedRowsAndFields() {
        linked(19);
        permit(Map.of(31L, Set.of(TcAiApprovalPort.MESSAGE_FIELD), 33L, TcAiApprovalPort.FLOW_FIELDS));
        when(flowPort.findFlowByMessageFlowKey(19,31)).thenReturn(Optional.of(new UiMessageFlow(31,"hidden","S6F11","E1",null,"{}","Collect","{}",List.of(),List.of())));
        when(flowPort.findFlowByMessageFlowKey(19,33)).thenReturn(Optional.of(new UiMessageFlow(33,"WF2","MSG2","E2",null,"{}","Collect","{}",List.of(),List.of())));
        var result = flow();
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        var item = result.items().getFirst();
        assertEquals("ETC_001:model:19:flow:31", item.ref());
        assertEquals(Map.of("identity", Map.of("messageName", "S6F11")), item.values());
        assertEquals(Map.of("identity", Map.of("workflowName", "WF2", "messageName", "MSG2")), result.items().getLast().values());
        verify(flowPort, never()).findFlowByMessageFlowKey(19,32);
        verify(flowPort, never()).findFlowSummaries(19);
        preserve("model-flow", result);
    }

    @Test void modelNameWithoutSuchEquipmentReadsTheApprovedVersion() {
        String model = "DEMO_MODEL_" + "가".repeat(80);
        permit(model, Map.of(31L, TcAiApprovalPort.FLOW_FIELDS));
        when(flowPort.findFlowByMessageFlowKey(19,31)).thenReturn(Optional.of(new UiMessageFlow(31,"WF","S6F11","E1",null,"{}","Collect","{}",List.of(),List.of())));
        var result = TcAiContextTools.flows(flowCall(model, model), equipment, flows, approvals);
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(model + ":model:19:flow:31", result.items().getFirst().ref());
        assertEquals(Map.of("identity", Map.of("workflowName", "WF", "messageName", "S6F11")), result.items().getFirst().values());
        assertEquals(AiToolResult.Status.FAILED, TcAiContextTools.flows(flowCall(model, "OTHER"), equipment, flows, approvals).status());
    }

    private static AiToolCall flowCall(String resource, String target) {
        return new AiToolCall("TC", "stage5-fixture", "tc.model.flows", "7", Set.of("EQP_READ", "MODEL_READ"), Map.of("eqp", resource),
                List.of(new AiToolCall.Target("EQP", target)), AT.plusSeconds(60), AT);
    }

    /** 브로커가 버릴 이름은 등록된 도구가 먼저 빼고 누락으로 알립니다. */
    @Test void registeredFlowToolReportsNamesTheBrokerWouldDrop() {
        linked(19);
        permit(Map.of(31L, TcAiApprovalPort.FLOW_FIELDS));
        when(flowPort.findFlowByMessageFlowKey(19,31)).thenReturn(
                Optional.of(new UiMessageFlow(31,"token=fake","S6F11","E1",null,"{}","Collect","{}",List.of(),List.of())),
                Optional.of(new UiMessageFlow(31,"WF=1","S6F11","E1",null,"{}","Collect","{}",List.of(),List.of())));
        var tool = new TcAiToolConfiguration(mock(com.nori.tc.ui.core.ai.TcAiReadService.class), approvals).tcAiModelFlows(equipment, flows, approvals);
        var dropped = tool.handler().handle(call("tc.model.flows", "7", Map.of("eqp", "ETC_001")));
        assertEquals(AiToolResult.Status.PARTIAL, dropped.status());
        assertEquals(List.of("publicProjection"), dropped.missingFields());
        assertEquals(Map.of("identity", Map.of("messageName", "S6F11")), dropped.items().getFirst().values());
        var shown = tool.handler().handle(call("tc.model.flows", "7", Map.of("eqp", "ETC_001")));
        assertEquals(AiToolResult.Status.SUCCESS, shown.status());
        assertEquals("ETC_001:model:19:flow:31", shown.items().getFirst().ref());
        assertEquals(Map.of("identity", Map.of("workflowName", "WF=1", "messageName", "S6F11")), shown.items().getFirst().values());
    }

    @Test void flowWithFortyCollectItemsFitsWithoutTruncationAndMarksMissingTriggerEvent() {
        var collect = IntStream.rangeClosed(1, 40).mapToObj(index -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("dcopItemKey", (long) index);
            row.put("modelVersionKey", 19L);
            row.put("dcopItemName", "TEMP_" + index);
            row.put("eventId", "E1");
            row.put("variableId", "VID" + index);
            row.put("collectionRule", UiDcopCollectionRule.LAST.name());
            row.put("calculationRule", "X*0.1");
            row.put("orderRule", index);
            return row;
        }).toList();
        var trigger = new LinkedHashMap<String, Object>();
        trigger.put("eventId", null);
        trigger.put("workflowFilter", "{}");
        var values = new LinkedHashMap<String, Object>();
        values.put("trigger", trigger);
        values.put("action", Map.of("actionDataIndex", "{}"));
        values.put("collect", collect);
        var item = TcAiContextTools.item("ETC_001:model:19:flow:31", "모델 Message Flow", values);
        assertEquals(40, ((List<?>) item.values().get("collect")).size());
        assertFalse(item.values().containsKey("textTruncated"));
        assertTrue(item.text().codePointCount(0, item.text().length()) <= 4000);
        var lines = item.text().lines().toList();
        assertTrue(lines.contains("Trigger > 이벤트 ID(eventId): 미등록"));
        assertTrue(lines.contains("Trigger > Workflow 필터(workflowFilter): 빈 객체({})"));
        assertTrue(lines.contains("Action > Action 데이터 인덱스(actionDataIndex): 빈 객체({})"));
        assertTrue(lines.contains("Collect(collect): 40건"));
        assertTrue(lines.contains("Collect 공통: 모델 버전 키(modelVersionKey): 19 | 이벤트 ID(eventId): E1"
                + " | 수집 규칙(collectionRule): LAST | 계산 규칙(calculationRule): X*0.1"));
        assertTrue(lines.contains("Collect 열: 수집 항목 키(dcopItemKey) | 수집 항목(dcopItemName) | 변수 ID(variableId) | 수집 순서(orderRule)"));
        assertEquals(IntStream.rangeClosed(1, 40).mapToObj(index ->
                        "Collect " + index + ": " + index + " | TEMP_" + index + " | VID" + index + " | " + index).toList(),
                lines.stream().filter(line -> line.matches("Collect [0-9]+: .*")).toList());
    }

    @Test void resourceDenialPreventsDetailAndClientCannotChooseModelVersion() {
        when(approvals.readFlows(eq("7"), eq(TcAiApprovalPort.FLOW_PERMISSIONS), eq("ETC_001"), any(), any(), any(AiToolResult.class)))
                .thenAnswer(invocation -> invocation.getArgument(5));
        assertEquals(AiToolResult.Status.DENIED, flow().status());
        var result = TcAiContextTools.flows(call("tc.model.flows", "7", Map.of("eqp","ETC_001","modelVersionKey",20)),
                equipment, flows, approvals);
        assertEquals(AiToolResult.Status.FAILED, result.status());
        verifyNoInteractions(equipment, flowPort);
    }

    @Test void noPublishedRowsAndModelMismatchDoNotReadUnapprovedDetails() {
        linked(19);
        permit(Map.of());
        assertEquals(AiToolResult.Status.EMPTY, flow().status());
        linked(20);
        assertEquals(AiToolResult.Status.DENIED, flow().status());
        verifyNoInteractions(flowPort);
    }

    private void permit(Map<Long, Set<String>> fields) { permit("ETC_001", fields); }

    private void permit(String resource, Map<Long, Set<String>> fields) {
        when(approvals.readFlows(eq("7"), eq(TcAiApprovalPort.FLOW_PERMISSIONS), eq(resource), any(), any(), any(AiToolResult.class)))
                .thenAnswer(invocation -> {
                    java.util.function.Function<TcAiApprovalPort.FlowAccess, AiToolResult> read = invocation.getArgument(4);
                    return read.apply(new TcAiApprovalPort.FlowAccess(19, fields));
                });
    }

    @Test void catalogIsNeverAnEquipmentAssociationAndNoWriteFacadeIsCalled() {
        active(7, Set.of("LIVE_MAP_DEMO_RUN_READ"));
        when(simulator.getScenarios(null)).thenReturn(List.of(new SimulatorScenarioCatalogItem("catalog-only","Catalog",9,"SECS",List.of("ALL"),true)));
        when(simulator.listRuns()).thenReturn(List.of(new SimulatorRunResponse("other-run","ALL","RUNNING",List.of(new SimulatorRunResponse.SimulatorTargetResponse("OTHER", "RUNNING","SECS",0,0,List.of())),AT.toString(),"catalog-only")));
        var result = TcAiContextTools.demo(call("tc.demo.scenarios","7",Map.of("eqp","ETC_001")),simulator,users,permissions);
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertTrue(result.missingFields().contains("equipmentScenarioAssociation"));
        assertFalse(result.items().getFirst().text().contains("other-run"));
        assertTrue(result.items().getFirst().text().contains("카탈로그 존재는 연결·실행 증거가 아님"));
        verify(simulator).getScenarios(null); verify(simulator).listRuns(); verifyNoMoreInteractions(simulator);
        preserve("catalog-only", result);
    }

    @Test void runTargetModeAndIdentityArePreservedWithoutInventingScenarioVersion() {
        active(7, Set.of("LIVE_MAP_DEMO_RUN_READ")); when(simulator.getScenarios(null)).thenReturn(List.of());
        when(simulator.listRuns()).thenReturn(List.of(new SimulatorRunResponse("run-1","EQUIPMENT_ONLY","RUNNING",List.of(new SimulatorRunResponse.SimulatorTargetResponse("ETC_001","RUNNING","SECS",2,0,List.of())),AT.toString(),"seed")));
        var result = TcAiContextTools.demo(call("tc.demo.scenarios","7",Map.of("eqp","ETC_001")),simulator,users,permissions);
        var values = result.items().getFirst().values(); assertEquals("run-1", values.get("runId"));
        assertEquals("EQUIPMENT_ONLY", values.get("mode")); assertNull(values.get("scenarioVersion"));
        // 실행 당시 버전·단계는 항상 비므로 누락이 아니라 observation 값으로 전합니다.
        assertTrue(result.missingFields().isEmpty());
        assertTrue(result.items().getFirst().text().contains("실행 당시 버전의 동일성은 확인 불가"));
        assertTrue(result.items().getFirst().text().lines().anyMatch("실행 당시 시나리오 버전(scenarioVersion): UNKNOWN"::equals));
        assertTrue(result.items().getFirst().text().lines().anyMatch("실행 당시 시나리오 단계(scenarioSteps): UNKNOWN"::equals));
        assertEquals(AiToolResult.Status.SUCCESS,result.status());
        preserve("demo-run", result);
    }

    @Test void absentSimulatorIsUnsupportedAndRevokedPermissionCannotReadIt() {
        active(7,Set.of("LIVE_MAP_DEMO_RUN_READ"));
        assertEquals(AiToolResult.Status.UNSUPPORTED,TcAiContextTools.demo(call("tc.demo.scenarios","7",Map.of("eqp","ETC_001")),null,users,permissions).status());
        active(7,Set.of());
        assertEquals(AiToolResult.Status.DENIED,TcAiContextTools.demo(call("tc.demo.scenarios","7",Map.of("eqp","ETC_001")),simulator,users,permissions).status());
        verifyNoInteractions(simulator);
    }

    @Test void unpublishedFlowSectionsDoNotAffectThePublishedIdentity() {
        linked(19);
        permit(Map.of(31L, TcAiApprovalPort.FLOW_FIELDS));
        var foreign = new UiModelDcopItem(1L, 20, "other", null, null, null, null, null, null);
        when(flowPort.findFlowByMessageFlowKey(19, 31)).thenReturn(Optional.of(new UiMessageFlow(
                31, "WF", "S6F11", "E1", null, "x".repeat(5000), "Collect", null, List.of(foreign), List.of(1L))));
        var result = flow();
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(Map.of("identity", Map.of("workflowName", "WF", "messageName", "S6F11")), result.items().getFirst().values());
        assertFalse(result.items().getFirst().text().contains("Collect"));
    }

    @Test void demoToolProjectedByContract() {
        var configuration = new TcAiToolConfiguration(new com.nori.tc.ui.core.ai.TcAiReadService(
                mock(com.nori.tc.ui.core.ai.TcAiReadPort.class), mock(com.nori.tc.ui.core.ai.TcAiReadPort.RedisReads.class)),
                new TcAiVisibleApprovals(Set.of(), null));
        var provider = new org.springframework.beans.factory.support.StaticListableBeanFactory(Map.of("simulator", simulator))
                .getBeanProvider(LiveMapSimulatorRunFacade.class);
        var tool = configuration.tcAiDemoScenarios(provider, users, permissions);
        assertEquals(TcAiPublicTool.DEMO.output(), tool.contract().outputSchema());
        var call = new AiToolCall("TC", "stage5-fixture", "tc.demo.scenarios", "7", Set.of("LIVE_MAP_DEMO_RUN_READ"),
                Map.of("eqp", "ETC_001"), List.of(), AT.plusSeconds(60), AT);
        active(7, Set.of("LIVE_MAP_DEMO_RUN_READ")); when(simulator.getScenarios(null)).thenReturn(List.of());
        when(simulator.listRuns()).thenReturn(List.of(new SimulatorRunResponse("run-1","EQUIPMENT_ONLY","RUNNING",List.of(new SimulatorRunResponse.SimulatorTargetResponse("ETC_001","RUNNING","SECS",2,0,List.of())),AT.toString(),"seed")));
        var result = tool.handler().handle(call);
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        var values = result.items().getFirst().values();
        assertEquals(Set.of("eqpId", "runId", "mode", "runState", "targetState", "scenarioId", "createdAt",
                "completedCycleCount", "erroredCycleCount", "observation"), values.keySet());
        assertTrue(TcAiPublicTool.DEMO.fields().containsAll(values.keySet()));
        assertFalse(values.containsKey("scenarioVersion"));
        active(7, Set.of());
        assertEquals(AiToolResult.Status.DENIED, tool.handler().handle(call).status());
    }

    @Test void emptyCatalogAndHistoryAreUnknownAssociationInsteadOfSuccessfulScenario() {
        active(7,Set.of("LIVE_MAP_DEMO_RUN_READ"));when(simulator.getScenarios(null)).thenReturn(List.of());when(simulator.listRuns()).thenReturn(List.of());
        var result=TcAiContextTools.demo(call("tc.demo.scenarios","7",Map.of("eqp","ETC_001")),simulator,users,permissions);
        assertEquals(AiToolResult.Status.PARTIAL,result.status());assertTrue(result.missingFields().contains("equipmentScenarioAssociation"));
    }
}
