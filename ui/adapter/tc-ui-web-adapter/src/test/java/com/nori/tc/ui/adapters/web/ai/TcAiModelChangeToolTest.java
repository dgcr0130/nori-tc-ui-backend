package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.api.AiToolResult.Status;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.core.modelchange.ModelChange;
import com.nori.tc.ui.core.modelchange.ModelChangeContext;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.EditState;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.MatchedBy;
import com.nori.tc.ui.core.modelchange.ModelContent;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.ModelProposalAnswer;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.common.model.UiVariableIdType;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelEventId;
import com.nori.tc.ui.domain.model.UiModelMesMessage;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import com.nori.tc.ui.domain.model.UiModelParam;
import com.nori.tc.ui.domain.model.UiModelReportId;
import com.nori.tc.ui.domain.model.UiModelSecsMessage;
import com.nori.tc.ui.domain.model.UiModelVariableId;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/** 모델 변경 도구 두 개가 계약의 칸·순서·상한으로 답하는지 확인합니다. */
class TcAiModelChangeToolTest {
    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");
    private static final List<String> NODES = List.of("model-parameter", "secs-message", "mes-message", "variableides", "reportides",
            "eventides", "workflow", "mdf", "dcop-itemes");
    private final ModelProposalService proposals = mock(ModelProposalService.class);

    @Test
    void contextListsTheModelThenCountsThenRows() {
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.of(context(content(List.of(parameter(1, "PORTCOUNT", "4"))))));
        var result = context("", Set.of("MODEL_READ", "MODEL_WRITE"));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(Map.of("model", Map.of("name", "DEMO_MODEL", "parent", "ROOT", "version", "EDIT", "status", "DEVELOP", "commInterface", "SECS",
                "matchedBy", "MODEL_NAME", "editState", "OTHER", "editOwner", "lee", "equipmentCount", 2)), result.items().getFirst().values());
        assertEquals(NODES, IntStream.rangeClosed(1, 9).mapToObj(index -> child(result.items().get(index), "count").get("node")).toList());
        assertEquals(List.of(1, 1, 1, 1, 1, 1, 1, 0, 0), IntStream.rangeClosed(1, 9).mapToObj(index -> child(result.items().get(index), "count").get("rows")).toList());
        assertEquals(17, result.items().size());
        var rows = result.items().subList(10, 17).stream().map(AiToolItem::values).toList();
        assertTrue(rows.contains(Map.of("row", Map.of("node", "model-parameter", "name", "PORTCOUNT", "value", "4", "description", "설명"))));
        assertTrue(rows.contains(Map.of("row", Map.of("node", "variableides", "name", "1001", "type", "SVID", "description", "설명"))));
        assertTrue(rows.contains(Map.of("row", Map.of("node", "reportides", "name", "R1", "value", "1001", "enabled", true, "description", "설명"))));
        assertTrue(rows.contains(Map.of("row", Map.of("node", "eventides", "name", "E1", "value", "R1", "enabled", false, "description", "설명"))));
        assertTrue(rows.contains(Map.of("flow", Map.of("workflowName", "WORK_IN", "messageName", "S6F11", "eventId", "E1", "transactionId", "T",
                "actionName", "ACT", "workflowFilter", "{\"a\":1}", "actionDataIndex", "{\"b\":2}"))));
        var fields = new HashSet<String>();
        result.items().forEach(item -> item.values().forEach((name, value) -> ((Map<?, ?>) value).keySet().forEach(key -> fields.add(name + "." + key))));
        assertEquals(Set.copyOf(TcAiPublicTool.MODEL_CHANGE_CONTEXT.fields()), fields);
        assertEquals(200, envelope(result).http());
    }

    @Test
    void bigModelIsCutAtOneHundredItemsWithAskedRowsFirst() {
        var parameters = IntStream.range(0, 200).mapToObj(index -> parameter(index, "P_%03d".formatted(index), "v")).toList();
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.of(context(content(parameters))));
        var result = context(" p_150 ,E_9", Set.of("MODEL_READ", "MODEL_WRITE"));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("itemLimit"), result.missingFields());
        assertEquals(100, result.items().size());
        assertEquals(200, child(result.items().get(1), "count").get("rows"));
        assertEquals("P_150", child(result.items().get(10), "row").get("name"));
        assertEquals("P_000", child(result.items().get(11), "row").get("name"));
        assertEquals("P_001", child(result.items().get(12), "row").get("name"));
        assertEquals(200, envelope(result).http());
        // 항목이 정확히 100개이면 다 준 것입니다.
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.of(context(content(parameters.subList(0, 84)))));
        assertEquals(Status.SUCCESS, context("", Set.of("MODEL_READ", "MODEL_WRITE")).status());
        assertEquals(100, context("", Set.of("MODEL_READ", "MODEL_WRITE")).items().size());
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.of(context(content(parameters.subList(0, 85)))));
        assertEquals(Status.PARTIAL, context("", Set.of("MODEL_READ", "MODEL_WRITE")).status());
    }

    @Test
    void longAndSecretValuesFollowTheExistingRules() {
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.of(context(content(List.of(parameter(1, "LONG", "가".repeat(2100)),
                parameter(2, "Password", "fake-value"), parameter(3, "NOTE", "token=fake-value"))))));
        var result = context("LONG,Password,NOTE", Set.of("MODEL_READ", "MODEL_WRITE"));
        String longText = (String) child(result.items().get(10), "row").get("value");
        assertEquals(2000, longText.length());
        assertTrue(longText.endsWith("…(이하 생략)"));
        assertFalse(result.toString().contains("fake-value"));
        assertEquals("[비공개]", child(result.items().get(12), "row").get("value"));
        assertEquals(Status.SUCCESS, result.status());
    }

    @Test
    void contextNeedsBothPermissionsAFittingFocusAndAnExistingModel() {
        assertEquals(Status.DENIED, context("", Set.of("MODEL_READ")).status());
        assertEquals(Status.FAILED, context("가".repeat(257), Set.of("MODEL_READ", "MODEL_WRITE")).status());
        verifyNoInteractions(proposals);
        when(proposals.read("DEMO_MODEL", 7)).thenReturn(Optional.empty());
        assertEquals(Status.EMPTY, context("가".repeat(256), Set.of("MODEL_READ", "MODEL_WRITE")).status());
    }

    @Test
    void createdProposalGivesItsIdAndWarnings() {
        var proposal = new ModelProposal(UUID.fromString("3f0c1f4e-6d0b-4c57-9f0e-0f5c0b7f9a11"), "job", "a".repeat(64), "EDIT_MODEL", 7, "kim",
                "DEMO_MODEL", UiProtocolType.SECS, 11, "EDIT", true, "b".repeat(64),
                List.of(new ModelChange(ModelChange.Op.REMOVE, "mes-message", "A", null, null, Map.of())), List.of(),
                List.of("지우려는 010-1234-5678 메시지를 쓰는 Flow가 있습니다."), ModelProposal.Status.PENDING, NOW, NOW.plusSeconds(86_400), null, null, null);
        when(proposals.propose("job", 7, "DEMO_MODEL", "[]")).thenReturn(Optional.of(new ModelProposalAnswer(proposal, List.of())));
        var result = propose(Set.of("MODEL_READ", "MODEL_WRITE"));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(Map.of("status", "CREATED", "proposalId", "3f0c1f4e-6d0b-4c57-9f0e-0f5c0b7f9a11", "expiresAt", "2026-12-26T00:00:00Z",
                "changeCount", 1, "problems", List.of(), "warnings", List.of("지우려는 [마스킹] 메시지를 쓰는 Flow가 있습니다."))),
                result.items().stream().map(AiToolItem::values).toList());
        assertEquals(200, envelope(result).http());
    }

    @Test
    void rejectedProposalGivesOnlyItsReasons() {
        when(proposals.propose("job", 7, "DEMO_MODEL", "[]")).thenReturn(Optional.of(new ModelProposalAnswer(null, List.of("이유 하나", "이유 둘"))));
        var result = propose(Set.of("MODEL_READ", "MODEL_WRITE"));
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(Map.of("status", "REJECTED", "problems", List.of("이유 하나", "이유 둘"))), result.items().stream().map(AiToolItem::values).toList());
        assertEquals(200, envelope(result).http());
    }

    @Test
    void proposalNeedsTheWritePermission() {
        assertEquals(Status.DENIED, propose(Set.of("MODEL_READ")).status());
        verify(proposals, never()).propose(any(), anyLong(), any(), any());
    }

    private AiToolResult context(String focus, Set<String> permissions) {
        return call(configuration().tcAiModelChangeContext(), permissions, Map.of("model", "DEMO_MODEL", "focus", focus));
    }

    private AiToolResult propose(Set<String> permissions) {
        return call(configuration().tcAiModelProposeChange(), permissions, Map.of("model", "DEMO_MODEL", "changes", "[]"));
    }

    private TcAiModelChangeToolConfiguration configuration() {
        return new TcAiModelChangeToolConfiguration(new TcAiVisibleApprovals(Set.of(), null), proposals);
    }

    private static AiToolResult call(AiToolRegistration tool, Set<String> permissions, Map<String, Object> arguments) {
        return tool.handler().handle(new AiToolCall("TC", "job", tool.toolId(), "7", permissions, arguments, List.of(),
                Instant.now().plusSeconds(20), NOW));
    }

    private static AiToolEnvelopeAssembler.Response envelope(AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "job", "tc.model.changeContext"), NOW, result);
    }

    private static Map<?, ?> child(AiToolItem item, String name) { return (Map<?, ?>) item.values().get(name); }

    private static ModelChangeContext context(ModelContent content) {
        var version = new UiModel(11, 1, "DEMO_MODEL", "ROOT", "EDIT", UiProtocolType.SECS, UiModelStatus.DEVELOP, null, "DEMO", null, null, "lee", "lee");
        return new ModelChangeContext(version, MatchedBy.MODEL_NAME, EditState.OTHER, "lee", NODES, content, 2);
    }

    private static ModelContent content(List<UiModelParam> parameters) {
        return new ModelContent(parameters, List.of(new UiModelSecsMessage(1, 11, "S6F11", "설명", null)), List.of(),
                List.of(new UiModelMesMessage(1, 11, "MES_A", "설명", null)),
                List.of(new UiModelVariableId(1, 11, "1001", UiVariableIdType.SVID, "설명", null)),
                List.of(new UiModelReportId(1, 11, "R1", "1001", true, "설명", null)),
                List.of(new UiModelEventId(1, 11, "E1", "R1", false, "설명", null)),
                List.of(new UiModelMessageFlow(1, 11, "WORK_IN", "S6F11", "E1", "T", "{\"a\":1}", "ACT", "{\"b\":2}", null)),
                Map.of(), List.of(), List.of(), List.of(), List.of());
    }

    private static UiModelParam parameter(long key, String name, String value) { return new UiModelParam(key, 11, name, value, "설명", null); }
}
