package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.api.AiToolResult.Status;
import com.nori.ai.integration.security.AiIdentityService;
import com.nori.ai.integration.tool.AiToolDispatcher;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.tc.ui.adapters.web.controller.EqpController;
import com.nori.tc.ui.adapters.web.controller.EqpParamController;
import com.nori.tc.ui.adapters.web.controller.ModelQueryController;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiReadPort.EquipmentFacts;
import com.nori.tc.ui.core.ai.TcAiReadPort.LineFacts;
import com.nori.tc.ui.core.ai.TcAiReadPort.Lot;
import com.nori.tc.ui.core.ai.TcAiReadPort.ModelFacts;
import com.nori.tc.ui.core.ai.TcAiReadPort.Work;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.eqp.EqpManagementSnapshot;
import com.nori.tc.ui.core.port.db.EqpParamCommandPort;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.EqpQueryPort.EqpRuntimeStateView;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.adapters.web.config.UiDualRequestProperties;
import com.nori.tc.ui.core.service.EqpManagementService;
import com.nori.tc.ui.domain.common.eqp.UiCarrierState;
import com.nori.tc.ui.domain.common.eqp.UiCarrierType;
import com.nori.tc.ui.domain.common.eqp.UiPortType;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.eqp.*;
import com.nori.tc.ui.domain.jar.UiBusinessJar;
import com.nori.tc.ui.domain.jar.UiGatewayJar;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelParam;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 설비 등록·파라미터·포트·운영·모델 도구의 값이 화면 컨트롤러의 응답과 같은지 대조합니다. */
class TcAiEqpToolTest {
    private static final Instant OBSERVED = Instant.parse("2026-12-24T01:00:00Z");
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-12-24T10:00:00.5+09:00");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String EQP = "ETC_001";
    private static final String V1 = "26.12.01.0000";
    private static final String V2 = "26.12.02.0000";
    private final TcAiReadPort port = mock(TcAiReadPort.class);
    private final EqpManagementService management = mock(EqpManagementService.class);
    private final EqpQueryPort equipment = mock(EqpQueryPort.class);

    @ParameterizedTest
    @EnumSource(UiProtocolType.class)
    void registrationIsOneItemEqualToTheManagementScreen(UiProtocolType comm) {
        // 다른 통신 방식의 행이 남아 있어도 설비가 쓰는 방식의 설정만 나가야 합니다.
        given(snapshot(eqp(comm, V1, 6100), List.of(parameter(1, "FLOW", V1, "125")), List.of()));
        when(port.readLine(2)).thenReturn(Optional.of(new LineFacts("LINE_A", "A 라인", true)));

        var result = call(TcAiPublicTool.REGISTRATION);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of(EQP), refs(result));
        var actual = (ObjectNode) values(result).getFirst();
        var screen = screen(eqpController().getManageDetail(EQP));
        assertEquals("LINE_A", actual.at("/line/lineCode").asString());
        assertEquals("A 라인", actual.at("/line/lineName").asString());
        for (String field : List.of("commInterface", "commMode", "isDev", "routePartition", "eqpIp", "eqpPort", "enabled",
                "appliedParamVersion", "logPolicy")) {
            assertEquals(screen.get(field), actual.get(field), field);
        }
        for (String field : List.of("modelName", "modelVersion", "status")) {
            assertEquals(screen.at("/modelBinding/" + field), actual.at("/model/" + field), field);
        }
        assertEquals(screen.at("/jars/gatewayJarFileName"), actual.at("/gatewayJar/jarFileName"));
        assertEquals(screen.at("/jars/businessJarFileName"), actual.at("/businessJar/jarFileName"));
        assertEquals(comm == UiProtocolType.SECS ? screen.get("hsmsSettings") : null, actual.get("hsms"));
        assertEquals(comm == UiProtocolType.SOCKET ? screen.get("socketSettings") : null, actual.get("socket"));
        if (comm == UiProtocolType.PLC) {
            var plc = (ObjectNode) actual.get("plc");
            assertEquals("[\"READ_STATUS\",\"READ_ALARM\"]", plc.remove("enabledPollGroups").toString());
            assertEquals(screen.get("plcSettings"), plc);
        } else assertFalse(actual.has("plc"));
        assertEquals(200, envelope(TcAiPublicTool.REGISTRATION, result).http());
    }

    @Test
    void unregisteredValuesHaveNoKeyAndTheStoredPortIsShownAsOnTheScreen() {
        var bare = new UiEqp(25L, EQP, 0, UiProtocolType.PLC, null, false, null, null, 0, 3, null, null, null, false,
                TIME, TIME, null, null);
        given(new EqpManagementSnapshot(bare, null, null, null, new UiEqpPlc(25, "MODBUS_TCP", null, 1, 1000, 3, List.of(), 1, TIME, TIME),
                null, null, null, List.of(), List.of(), List.of(), null, null));
        var result = call(TcAiPublicTool.REGISTRATION);
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(Map.of("commInterface", "PLC", "isDev", false, "enabled", false, "eqpPort", 0, "plc", Map.of("plcProtocol", "MODBUS_TCP",
                "unitId", 1, "pollTimeoutMs", 1000, "reconnectMaxRetries", 3, "enabledPollGroups", List.of())), result.items().getFirst().values());
        assertEquals(0, screen(eqpController().getManageDetail(EQP)).get("eqpPort").asInt());
        verify(port, never()).readLine(anyLong());
    }

    @Test
    void appliedVersionWithoutParametersIsNotAppliedAsOnTheScreen() {
        given(snapshot(eqp(UiProtocolType.SECS, V2, 6100), List.of(parameter(1, "FLOW", V1, "125")), List.of()));
        assertTrue(screen(eqpController().getManageDetail(EQP)).get("appliedParamVersion").isNull());
        assertFalse(values(call(TcAiPublicTool.REGISTRATION)).getFirst().has("appliedParamVersion"));
        assertFalse(values(call(TcAiPublicTool.PARAMETERS)).getFirst().get("currentlyApplied").asBoolean());
    }

    @Test
    void parametersEqualTheScreenForEveryVersion() {
        var rows = List.of(parameter(1, "FLOW", V1, "125 sccm"), parameter(2, "TEMP", V1, null), parameter(3, "FLOW", V2, "130 sccm"));
        given(snapshot(eqp(UiProtocolType.SECS, V1, 6100), rows, List.of()));
        when(equipment.findParamsByEqpIdAndVersion(eq(EQP), anyString())).thenAnswer(invocation -> rows.stream()
                .filter(row -> row.paramVersion().equals(invocation.getArgument(1))).toList());

        var result = call(TcAiPublicTool.PARAMETERS);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("ETC_001:parameter:1", "ETC_001:parameter:2", "ETC_001:parameter:3"), refs(result));
        var actual = values(result);
        var expected = new ArrayList<JsonNode>();
        for (String version : List.of(V1, V2)) {
            screen(new EqpParamController(equipment, mock(EqpParamCommandPort.class)).getParams(EQP, version)).forEach(expected::add);
        }
        for (int i = 0; i < expected.size(); i++) {
            for (String field : List.of("paramName", "paramValue", "description")) {
                assertEquals(expected.get(i).path(field).asStringOpt(), actual.get(i).path(field).asStringOpt(), field);
            }
            assertEquals("2026-12-24T01:00:00.500Z", actual.get(i).get("updatedAt").asString());
        }
        assertEquals(List.of(true, true, false), actual.stream().map(row -> row.get("currentlyApplied").asBoolean()).toList());
        assertEquals(List.of(V1, V1, V2), actual.stream().map(row -> row.get("paramVersion").asString()).toList());
        assertFalse(actual.get(1).has("paramValue"));
    }

    @Test
    void secretNamedParametersAreMarkedPrivateUnlessTheyHaveNoValue() {
        assertEquals("[비공개]", TcAiTextMasker.mask("[비공개]"));
        var names = List.of("API_TOKEN", "password", "private_key", "password_timeout");
        var stored = java.util.Arrays.asList("FAKE_ONLY_MARKER", null, "", "30");
        var expected = java.util.Arrays.asList("[비공개]", null, null, "30");
        given(snapshot(eqp(UiProtocolType.SECS, V1, 6100), IntStream.range(0, 4)
                .mapToObj(i -> parameter(i + 1, names.get(i), V1, stored.get(i))).toList(), List.of()));
        when(port.readModels(EQP)).thenReturn(List.of(new ModelFacts(model(), IntStream.range(0, 4)
                .mapToObj(i -> new UiModelParam(i + 1, 3, names.get(i), stored.get(i), null, TIME)).toList(), List.of(), List.of(), List.of())));
        for (var tool : List.of(TcAiPublicTool.PARAMETERS, TcAiPublicTool.MODEL)) {
            var result = call(tool);
            assertEquals(Status.SUCCESS, result.status());
            var shown = new java.util.HashMap<String, String>();
            for (JsonNode item : values(result)) {
                var row = tool == TcAiPublicTool.MODEL ? item.path("row") : item;
                if (row.has("paramName")) shown.put(row.get("paramName").asString(), row.has("paramValue") ? row.get("paramValue").asString() : null);
            }
            assertEquals(4, shown.size());
            for (int i = 0; i < 4; i++) assertEquals(expected.get(i), shown.get(names.get(i)), tool + " " + names.get(i));
            assertThat(new String(envelope(tool, result).body(), java.nio.charset.StandardCharsets.UTF_8))
                    .doesNotContain("FAKE_ONLY_MARKER");
        }
    }

    @Test
    void appliedThenNewestVersionsSurviveTheResponseLimitAndDraftsComeLast() {
        var rows = new ArrayList<UiEqpParam>();
        rows.add(parameter(900, "FLOW", "EDIT", "초안"));
        rows.add(parameter(901, "FLOW", "v1.0", "생성 시각이 없는 이전 버전"));
        IntStream.range(0, 60).forEach(i -> rows.add(parameter(100 + i, "P%02d".formatted(i), V2, "새 값")));
        IntStream.range(0, 60).forEach(i -> rows.add(parameter(200 + i, "P%02d".formatted(i), V1, "적용 값")));
        given(snapshot(eqp(UiProtocolType.SECS, V1, 6100), rows, List.of()));

        var result = call(TcAiPublicTool.PARAMETERS);
        assertEquals(122, result.items().size());
        assertEquals(List.of("ETC_001:parameter:901", "ETC_001:parameter:900"), refs(result).subList(120, 122));

        var root = JSON.readTree(envelope(TcAiPublicTool.PARAMETERS, result).body());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals("truncatedItems", root.at("/missingFields/0").asString());
        assertEquals(100, root.at("/data/items").size());
        for (int i = 0; i < 100; i++) {
            var row = root.at("/data/items/" + i + "/values");
            assertEquals(i < 60, row.get("currentlyApplied").asBoolean());
            assertEquals(i < 60 ? V1 : V2, row.get("paramVersion").asString());
        }
    }

    @Test
    void portsFollowPortNumbersAndEqualTheScreen() {
        var ports = List.of(new UiEqpPortStatus(71, 25, "1", UiPortType.LOAD_PORT, "READY", "CARRIER-1", UiCarrierType.FOUP, UiCarrierState.CLAMPED, TIME),
                new UiEqpPortStatus(80, 25, "10", null, "DOWN", null, null, null, TIME),
                new UiEqpPortStatus(72, 25, "2", UiPortType.UNLOAD_PORT, "DOWN", null, null, UiCarrierState.UNKNOWN, TIME));
        given(snapshot(eqp(UiProtocolType.SECS, null, 6100), List.of(), ports));

        var result = call(TcAiPublicTool.PORTS);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("ETC_001:port:71", "ETC_001:port:72", "ETC_001:port:80"), refs(result));
        for (JsonNode expected : screen(eqpController().getManageDetail(EQP)).get("portStatuses")) {
            var actual = values(result).stream().filter(row -> row.get("portId").equals(expected.get("portId"))).findFirst().orElseThrow();
            for (String field : List.of("portType", "portState", "carrierId", "carrierType", "carrierState")) {
                assertEquals(expected.path(field).asStringOpt(), actual.path(field).asStringOpt(), field);
            }
            assertEquals(TIME.toInstant(), Instant.parse(actual.get("updatedAt").asString()));
        }
    }

    @ParameterizedTest
    @EnumSource(value = TcAiPublicTool.class, names = {"REGISTRATION", "PARAMETERS", "PORTS"})
    void missingEquipmentIsEmptyAndFailuresStayFailures(TcAiPublicTool tool) {
        when(management.getManageDetail(EQP)).thenReturn(Optional.empty());
        var empty = call(tool);
        assertEquals(Status.EMPTY, empty.status());
        assertEquals("EMPTY", JSON.readTree(envelope(tool, empty).body()).get("status").asString());

        clearInvocations(management);
        assertEquals(Status.DENIED, call(tool, Map.of("eqp", EQP), Set.of(), Set.of()).status());
        assertEquals(Status.FAILED, call(tool, Map.of("eqp", " "), Set.of("EQP_READ"), Set.of()).status());
        assertEquals(Status.FAILED, call(tool, Map.of("scope", EQP), Set.of("EQP_READ"), Set.of()).status());
        verifyNoInteractions(management);

        when(management.getManageDetail(EQP)).thenThrow(new IllegalStateException("시험 저장소 장애"));
        withTool(tool, Set.of(), registration -> {
            try (var dispatcher = new AiToolDispatcher(Clock.fixed(OBSERVED, ZoneOffset.UTC), 8, 0, Duration.ofSeconds(60))) {
                var failure = assertThrows(AiIdentityService.Failure.class, () -> dispatcher.execute(registration.handler(),
                        OBSERVED.plusSeconds(10), ignored -> toolCall(tool, Map.of("eqp", EQP), Set.of("EQP_READ"))));
                assertEquals(503, failure.status());
                assertEquals("SOURCE_UNAVAILABLE", failure.code());
            }
        });
    }

    @Test
    void lineFailureIsNotReportedAsAnUnregisteredLine() {
        given(snapshot(eqp(UiProtocolType.SECS, V1, 6100), List.of(), List.of()));
        when(port.readLine(2)).thenThrow(new IllegalStateException("시험 저장소 장애"));
        assertThrows(IllegalStateException.class, () -> call(TcAiPublicTool.REGISTRATION));
    }

    @Test
    void equipmentWithoutParametersOrPortsIsEmpty() {
        given(snapshot(eqp(UiProtocolType.SECS, null, 6100), List.of(), List.of()));
        assertEquals(Status.EMPTY, call(TcAiPublicTool.PARAMETERS).status());
        assertEquals(Status.EMPTY, call(TcAiPublicTool.PORTS).status());
        assertEquals(Status.SUCCESS, call(TcAiPublicTool.REGISTRATION).status());
    }

    @Test
    void blockedFieldsDisappearAndAreReported() {
        given(snapshot(eqp(UiProtocolType.SECS, V1, 6100), List.of(parameter(1, "FLOW", V1, "BLOCKED_MARKER")),
                List.of(new UiEqpPortStatus(71, 25, "1", null, "READY", "BLOCKED_CARRIER", null, null, TIME))));
        assertBlocked(TcAiPublicTool.REGISTRATION, "hsms.t3Timeout", "\"t3Timeout\"", "t5Timeout");
        assertBlocked(TcAiPublicTool.PARAMETERS, "paramValue", "BLOCKED_MARKER", "FLOW");
        assertBlocked(TcAiPublicTool.PORTS, "carrierId", "BLOCKED_CARRIER", "READY");
    }

    @Test
    void operationalStatesEqualTheScreenAndOnlyASingleLotIsCurrent() {
        var state = new EqpRuntimeStateView("REMOTE", "RUN", "CONNECTED", "STARTED");
        when(equipment.findRuntimeStateByEqpId(EQP)).thenReturn(Optional.of(state));
        var one = new Lot(1, 9, "CARRIER-1", "LOT-1", null, null, TIME);
        var two = new Lot(2, 9, "CARRIER-2", "LOT-2", null, null, TIME);
        when(port.readEquipment(EQP)).thenReturn(Optional.of(facts(state, List.of(one))));
        var single = call(TcAiPublicTool.OPERATIONAL);
        assertEquals(Status.SUCCESS, single.status());
        assertEquals(screen(eqpController().getRuntimeState(EQP)), values(single).getFirst().get("runtimeState"));
        assertEquals("{\"carrierId\":\"CARRIER-1\",\"lotId\":\"LOT-1\"}", values(single).getFirst().get("currentLot").toString());

        when(port.readEquipment(EQP)).thenReturn(Optional.of(facts(state, List.of(one, two))));
        var multiple = call(TcAiPublicTool.OPERATIONAL);
        assertEquals(Status.CONFLICT, multiple.status());
        assertFalse(values(multiple).getFirst().has("currentLot"));
    }

    @Test
    void modelValuesEqualTheModelScreen() {
        var model = model();
        var rows = List.of(new UiModelParam(8, 3, "PORTCOUNT", "4", "포트 수", TIME), new UiModelParam(7, 3, "RECIPE", "A\nB", null, TIME));
        when(port.readModels(EQP)).thenReturn(List.of(new ModelFacts(model, rows, List.of(), List.of(), List.of())));
        var models = mock(ModelCrudPort.class);
        var details = mock(ModelDetailQueryPort.class);
        when(models.findByModelVersionKey(3)).thenReturn(Optional.of(model));
        when(details.findParamsByModelVersionKey(3)).thenReturn(rows);
        var controller = new ModelQueryController(models, details);

        var result = call(TcAiPublicTool.MODEL);

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("3", "3:model-parameter:8", "3:model-parameter:7"), refs(result));
        var actual = values(result);
        var info = screen(controller.get(3));
        for (String field : List.of("maker", "modelName", "modelVersion", "status")) assertEquals(info.get(field), actual.getFirst().get(field), field);
        var screenRows = screen(controller.getDetail(3, "model-parameter")).get("rows");
        for (int i = 0; i < rows.size(); i++) {
            assertEquals(screenRows.at("/" + i + "/values/0"), actual.get(i + 1).at("/row/paramName"));
            assertEquals(screenRows.at("/" + i + "/values/1"), actual.get(i + 1).at("/row/paramValue"));
        }
    }

    @Test
    void modelReadByNameShowsTheVersionItRead() {
        var row = new UiModelParam(8, 3, "PORTCOUNT", "4", null, TIME);
        when(port.readModels("ETC_MODEL")).thenReturn(List.of(new ModelFacts(model(), List.of(row), List.of(), List.of(), List.of())));
        var result = call(TcAiPublicTool.MODEL, Map.of("eqp", "ETC_MODEL"), Set.of("MODEL_READ"), Set.of());
        assertEquals(Status.SUCCESS, result.status());
        assertEquals(List.of("3", "3:model-parameter:8"), refs(result));
        assertEquals(Map.of("modelName", "ETC_MODEL", "modelVersion", "v3", "status", "OPERATE", "maker", "시험 제조사"), result.items().getFirst().values());
        assertEquals(Status.DENIED, call(TcAiPublicTool.MODEL, Map.of("eqp", "ETC_MODEL"), Set.of("EQP_READ"), Set.of()).status());
    }

    private void assertBlocked(TcAiPublicTool tool, String field, String hidden, String visible) {
        var result = call(tool, Map.of("eqp", EQP), Set.of("EQP_READ"), Set.of(field));
        assertEquals(Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain(hidden).contains(visible);
    }

    private void given(EqpManagementSnapshot snapshot) {
        when(management.getManageDetail(EQP)).thenReturn(Optional.of(snapshot));
    }

    private EqpController eqpController() {
        return new EqpController(equipment, management, mock(UiDualRequestProperties.class));
    }

    /** 화면이 받는 JSON의 data입니다. */
    private static JsonNode screen(org.springframework.http.ResponseEntity<?> response) {
        assertEquals(200, response.getStatusCode().value());
        return JSON.readTree(JSON.writeValueAsString(response.getBody())).get("data");
    }

    private static List<JsonNode> values(AiToolResult result) {
        return result.items().stream().map(item -> JSON.readTree(JSON.writeValueAsString(item.values()))).toList();
    }

    private static List<String> refs(AiToolResult result) { return result.items().stream().map(AiToolItem::ref).toList(); }

    private AiToolResult call(TcAiPublicTool tool) {
        return call(tool, Map.of("eqp", EQP), Set.of("EQP_READ", "MODEL_READ"), Set.of());
    }

    private AiToolResult call(TcAiPublicTool tool, Map<String, Object> arguments, Set<String> permissions, Set<String> blocked) {
        var result = new AiToolResult[1];
        withTool(tool, blocked, registration -> result[0] = registration.handler().handle(toolCall(tool, arguments, permissions)));
        return result[0];
    }

    private void withTool(TcAiPublicTool tool, Set<String> blocked, java.util.function.Consumer<AiToolRegistration> use) {
        var configuration = new TcAiToolConfiguration(new TcAiReadService(port, mock(TcAiReadPort.RedisReads.class)),
                new TcAiVisibleApprovals(blocked, 3L));
        use.accept(switch (tool) {
            case REGISTRATION -> configuration.tcAiEqpRegistration(management);
            case PARAMETERS -> configuration.tcAiEqpParameters(management);
            case PORTS -> configuration.tcAiEqpPorts(management);
            case OPERATIONAL -> configuration.tcAiOperationalSnapshot();
            case MODEL -> configuration.tcAiModelRead();
            default -> throw new IllegalArgumentException(tool.id());
        });
    }

    private static AiToolCall toolCall(TcAiPublicTool tool, Map<String, Object> arguments, Set<String> permissions) {
        return new AiToolCall("TC", "fixture-job", tool.id(), "7", permissions, arguments, List.of(), OBSERVED.plusSeconds(10), OBSERVED);
    }

    private static AiToolEnvelopeAssembler.Response envelope(TcAiPublicTool tool, AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(new AiToolEnvelopeAssembler.Identity("1", "TC", "fixture-job", tool.id()), OBSERVED, result);
    }

    private static EquipmentFacts facts(EqpRuntimeStateView state, List<Lot> lots) {
        return new EquipmentFacts(eqp(UiProtocolType.SECS, V1, 6100), state,
                List.of(new Work(9, 25, "WORK-1", null, 1, "start", TIME, null, null, TIME, TIME, lots)));
    }

    private static UiEqp eqp(UiProtocolType comm, String appliedParamVersion, int eqpPort) {
        return new UiEqp(25L, EQP, 2, comm, "ACTIVE", true, 4, "10.0.0.25", eqpPort, 3, appliedParamVersion, 51L, 52L, true,
                TIME, TIME, null, null);
    }

    private static UiModel model() {
        return new UiModel(3, 4, "ETC_MODEL", null, "v3", UiProtocolType.SECS, UiModelStatus.OPERATE, "설명", "시험 제조사",
                TIME, TIME, null, null);
    }

    private static EqpManagementSnapshot snapshot(UiEqp eqp, List<UiEqpParam> parameters, List<UiEqpPortStatus> ports) {
        return new EqpManagementSnapshot(eqp, model(),
                new UiEqpHsms(25, 101, 45, 10, 5, 11, 6, false, 30, 5_000_000_000L, TIME, TIME),
                new UiEqpSocket(25, "LINE_BASED", "UTF-8", true, 20, 31, 32, 65536, false, TIME, TIME),
                new UiEqpPlc(25, "MODBUS_TCP", "TCP", 7, 1500, 4, List.of("READ_STATUS", "READ_ALARM"), 6, TIME, TIME),
                new UiEqpLogPolicy(25, com.nori.tc.ui.domain.common.eqp.UiLogLevel.DEBUG, 14, "/logs/etc", TIME), null, null, ports, parameters,
                List.of(version(91, V1, 1), version(92, V2, 2)).stream()
                        .filter(version -> parameters.stream().anyMatch(row -> version.paramVersion().equals(row.paramVersion()))).toList(),
                new UiGatewayJar(51, "etc-gateway.jar", new byte[0], TIME, TIME, null, null),
                new UiBusinessJar(52, "etc-business.jar", new byte[0], TIME, TIME, null, null));
    }

    private static UiEqpParamVersion version(long key, String version, int day) {
        return new UiEqpParamVersion(key, 25, version, "버전 설명", TIME.withDayOfMonth(day), TIME, null, null);
    }

    private static UiEqpParam parameter(long key, String name, String version, String value) {
        return new UiEqpParam(key, 25, name, version, value, name + " 설명", null, TIME);
    }
}
