package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.*;
import com.nori.ai.integration.tool.AiToolDispatcher;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import com.nori.ai.integration.security.AiIdentityService;
import com.nori.tc.ui.adapters.web.config.UiWebAdapterModuleConfiguration;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiReadPort.*;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.eqp.EqpManagementSnapshot;
import com.nori.tc.ui.core.port.db.*;
import com.nori.tc.ui.core.properties.UiAuthProperties;
import com.nori.tc.ui.core.service.EqpManagementService;
import com.nori.tc.ui.domain.eqp.*;
import com.nori.tc.ui.domain.jar.UiBusinessJar;
import com.nori.tc.ui.domain.jar.UiGatewayJar;
import com.nori.tc.ui.domain.model.*;
import com.nori.tc.ui.domain.common.eqp.*;
import com.nori.tc.ui.domain.common.model.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.assertThat;

/** 필드표·항목 단위·상태·공통 외피 절삭을 실제 공개 API로 연결해 확인합니다. */
class TcAiToolConfigurationTest {
    private static final Instant OBSERVED = Instant.parse("2026-11-23T01:00:00Z");
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-11-23T10:00+09:00");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String REGISTRATION_TOOL = "tc.eqp.readRegistration";
    private static final String APPROVED = "승인된 업무 자료";
    /** {@link #registrationDetail}의 설비에서 하위 묶음을 뺀 계약 필드입니다. */
    private static final Map<String, Object> REGISTERED = Map.of("appliedParamVersion", "26.11.24.0001", "commInterface", "SECS",
            "commMode", "ACTIVE", "enabled", true, "eqpIp", "10.0.0.25", "eqpPort", 5000, "isDev", false, "routePartition", 1);
    private final TcAiReadPort port = mock(TcAiReadPort.class);
    private final EqpManagementService management = mock(EqpManagementService.class);
    private final TcAiToolConfiguration configuration = new TcAiToolConfiguration(new TcAiReadService(port, mock(TcAiReadPort.RedisReads.class)),
            new TcAiVisibleApprovals(Set.of(), 3L));

    @Test
    void conflictingLotsProjectOnlyLotStatusAndWorkIdsWithoutNestedLots() {
        var eqp = new UiEqp(1L, "EQP", 2, UiProtocolType.SECS, null, true, 4, null, 5000,
                3, null, null, null, true, TIME, TIME, null, null);
        var lots = IntStream.rangeClosed(1, 101)
                .mapToObj(i -> new Lot(i, 9, null, "LOT%03d-TRACKING-%s".formatted(i, "A".repeat(28)), null, null, TIME))
                .toList();
        var work = new Work(9, 1, null, null, null, "start", TIME, null, null, TIME, TIME, lots);
        when(port.readEquipment("EQP")).thenReturn(Optional.of(new EquipmentFacts(eqp, null, List.of(work))));
        var result = snapshot(Map.of("eqp", "EQP"));
        assertEquals(AiToolResult.Status.CONFLICT, result.status());
        var item = result.items().getFirst();
        assertEquals("EQP", item.ref());
        assertNull(item.time());
        assertEquals(APPROVED, item.text());
        // 작업 ID가 없는 작업은 공개 목록에서 빠지고, 실시간 상태가 없으면 runtimeState도 나가지 않습니다.
        assertEquals(Map.of("activeWorks", List.of(), "lotStatus", "MULTI"), item.values());
        var envelope = JSON.readTree(assemble(configuration.tcAiOperationalSnapshot().toolId(), result).body());
        assertEquals("CONFLICT", envelope.get("status").asString());
        assertEquals(1, envelope.at("/data/items").size());
        assertEquals(0, envelope.get("missingFields").size());
        assertThat(envelope.toString()).doesNotContain("LOT1");
    }

    @Test
    void snapshotProjectsOnlyContractFieldsWithApprovedText() {
        var eqp = new UiEqp(25L, "CLN_001", 2, UiProtocolType.SECS, null, false, 1, "10.0.0.5", 5000,
                3, null, null, null, true, TIME, TIME, null, null);
        when(port.readEquipment("CLN_001")).thenReturn(Optional.of(new EquipmentFacts(eqp,
                new EqpQueryPort.EqpRuntimeStateView("OFFLINE", "DOWN", null, "STARTED"), List.of())));
        var item = snapshot(Map.of("eqp", "CLN_001")).items().getFirst();
        assertEquals(APPROVED, item.text());
        assertEquals(Map.of("activeWorks", List.of(), "lotStatus", "UNKNOWN", "runtimeState",
                        Map.of("controlState", "OFFLINE", "eqpState", "DOWN", "desiredState", "STARTED")), item.values());
    }

    @Test
    void activeWorksProjectToWorkIdsWithoutMessagesOrLots() {
        var eqp = new UiEqp(1L, "EQP", 2, null, null, false, null, null, 0, 3, null, null, null, true, null, null, null, null);
        var lot = new Lot(5, 9, null, "LOT1", null, null, TIME);
        var work = new Work(9, 1, "W1", null, null, "start", TIME, null, "첫 줄\r\n둘째 줄", TIME, TIME, List.of(lot));
        when(port.readEquipment("EQP")).thenReturn(Optional.of(new EquipmentFacts(eqp, null, List.of(work))));
        var result = snapshot(Map.of("eqp", "EQP"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(Map.of("activeWorks", List.of("W1"), "lotStatus", "ACTIVE", "currentLot", Map.of("lotId", "LOT1")), result.items().getFirst().values());
    }

    @Test
    void emptyValuesAndLiteralStringsHaveDistinctTextWithoutChangingValues() {
        var conditions = new LinkedHashMap<String, Object>();
        conditions.put("eqp", null);
        conditions.put("from", List.of());
        conditions.put("to", Map.of());
        var values = new LinkedHashMap<String, Object>();
        values.put("currentLot", null);
        values.put("activeWorks", List.of());
        values.put("tags", Map.of());
        values.put("paramName", "");
        values.put("paramValue", "\\");
        values.put("description", "{}");
        values.put("logPath", " ");
        values.put("charset", "UTF-8");
        values.put("mesMessage", "첫\r\n\u0085\u2028\u2029둘");
        values.put("messageName", "😀");
        values.put("maker", "𐐀");
        var item = TcAiToolValues.item("fixture", "표기 시험", conditions, values);
        assertEquals(String.join("\n",
                "[표기 시험]",
                "조회 조건 > 설비(eqp): 미등록",
                "조회 조건 > 시작 시각(from): 0건",
                "조회 조건 > 종료 시각(to): 비어 있음",
                "현재 LOT(currentLot): 미등록",
                "진행 작업(activeWorks): 0건",
                "태그(tags): 비어 있음",
                "파라미터 이름(paramName): 빈 문자열(\"\")",
                "파라미터 값(paramValue): 글자·숫자 없는 문자열 \"\\\"(1자)",
                "설명(description): 글자·숫자 없는 문자열 \"{}\"(2자)",
                "로그 경로(logPath): 글자·숫자 없는 문자열 \" \"(1자)",
                "문자 인코딩(charset): UTF-8",
                "MES 메시지(mesMessage): 첫 둘",
                "메시지 이름(messageName): 글자·숫자 없는 문자열 \"😀\"(1자)",
                "제조사(maker): 𐐀"), item.text());
        assertEquals(values, item.values());
    }

    @Test
    void scalarListsPutCountAndFormattedValuesOnOneLine() {
        var values = new LinkedHashMap<String, Object>();
        values.put("permissionCodes", List.of("A", "B", "C"));
        values.put("enabledPollGroups", Arrays.asList(null, "{}"));
        assertEquals(String.join("\n",
                "[표기 시험]",
                "실효 권한 코드(permissionCodes) 3건: A, B, C",
                "활성 폴링 그룹(enabledPollGroups) 2건: 미등록, 글자·숫자 없는 문자열 \"{}\"(2자)"),
                TcAiToolValues.item("fixture", "표기 시험", Map.of(), values).text());
    }

    @Test
    void mapListUsesCommonColumnsAndRendersFilledAndEmptyNestedListsByRow() {
        var lot = new LinkedHashMap<String, Object>();
        lot.put("carrierId", "C1");
        lot.put("lotId", "L1");
        var first = new LinkedHashMap<String, Object>();
        first.put("workId", "W1");
        first.put("workState", "RUN");
        first.put("endTime", null);
        first.put("lots", List.of(lot));
        var second = new LinkedHashMap<>(first);
        second.put("workId", "W2");
        second.put("endTime", "2026-01-01T00:00:00Z");
        second.put("lots", List.of());
        assertEquals(String.join("\n",
                "[표기 시험]",
                "진행 작업(activeWorks): 2건",
                "진행 작업 공통: 작업 상태(workState): RUN",
                "진행 작업 열: 작업 ID(workId) | 종료 시각(endTime)",
                "진행 작업 1: W1 | 미등록",
                "진행 작업 1 > LOT(lots): 1건",
                "진행 작업 1 > LOT 열: 캐리어 ID(carrierId) | LOT ID(lotId)",
                "진행 작업 1 > LOT 1: C1 | L1",
                "진행 작업 2: W2 | 2026-01-01T00:00:00Z",
                "진행 작업 2 > LOT(lots): 0건"),
                TcAiToolValues.item("fixture", "표기 시험", Map.of(), Map.of("activeWorks", List.of(first, second))).text());
    }

    @Test
    void mapListWithOnlyCommonCellsOmitsColumnHeaderAndRows() {
        var first = new LinkedHashMap<String, Object>();
        first.put("workState", "RUN");
        first.put("endTime", null);
        first.put("lots", List.of());
        first.put("tags", Map.of());
        var second = new LinkedHashMap<>(first);
        second.put("endTime", "미등록");
        assertEquals(String.join("\n",
                "[표기 시험]",
                "진행 작업(activeWorks): 2건",
                "진행 작업 공통: 작업 상태(workState): RUN | 종료 시각(endTime): 미등록 | LOT(lots): 0건 | 태그(tags): 비어 있음"),
                TcAiToolValues.item("fixture", "표기 시험", Map.of(), Map.of("activeWorks", List.of(first, second))).text());
    }

    @Test
    void mapListUsesFirstSeenColumnOrderAndDistinguishesMissingKeysFromNulls() {
        var first = new LinkedHashMap<String, Object>();
        first.put("workId", "W1");
        first.put("endTime", null);
        var second = new LinkedHashMap<String, Object>();
        second.put("startTime", "2026-01-01T00:00:00Z");
        second.put("workId", "W2");
        assertEquals(String.join("\n",
                "[표기 시험]",
                "진행 작업(activeWorks): 2건",
                "진행 작업 열: 작업 ID(workId) | 종료 시각(endTime) | 시작 시각(startTime)",
                "진행 작업 1: W1 | 미등록 | 키 없음",
                "진행 작업 2: W2 | 키 없음 | 2026-01-01T00:00:00Z"),
                TcAiToolValues.item("fixture", "표기 시험", Map.of(), Map.of("activeWorks", List.of(first, second))).text());
    }

    @Test
    void mixedAndNestedListElementsAreRejectedWithTheFieldKey() {
        var row = Map.of("workId", "W1");
        for (List<?> list : List.of(List.of(row, "W2"), List.of("W2", row), List.of(List.of()), List.of("W2", List.of("W3")))) {
            var failure = assertThrows(IllegalStateException.class,
                    () -> TcAiToolValues.item("fixture", "표기 시험", Map.of(), Map.of("activeWorks", list)));
            assertTrue(failure.getMessage().contains("activeWorks"));
        }
    }

    @Test
    void lotDetailsOutsideContractDoNotLeave() {
        var eqp = new UiEqp(25L, "CLN_001", 2, UiProtocolType.SECS, null, false, 1, "10.0.0.5", 5000,
                3, null, null, null, true, TIME, TIME, null, null);
        var lots = IntStream.rangeClosed(1, 22).mapToObj(i -> new Lot(i, 9, "CARRIER01", "LOT%04d".formatted(i), null, null, TIME)).toList();
        var work = new Work(9, 25, "W9", "OP01", 1, "start", TIME, null, null, TIME, TIME, lots);
        when(port.readEquipment("CLN_001")).thenReturn(Optional.of(new EquipmentFacts(eqp,
                new EqpQueryPort.EqpRuntimeStateView("OFFLINE", "DOWN", null, "STARTED"), List.of(work))));
        var result = snapshot(Map.of("eqp", "CLN_001"));
        assertEquals(Map.of("activeWorks", List.of("W9"), "lotStatus", "MULTI", "runtimeState",
                        Map.of("controlState", "OFFLINE", "eqpState", "DOWN", "desiredState", "STARTED")),
                result.items().getFirst().values());
        String envelope = new String(assemble("tc.eqp.getOperationalSnapshot", result).body(), StandardCharsets.UTF_8);
        assertThat(envelope).doesNotContain("CARRIER01", "LOT0001", "OP01", "10.0.0.5");
        assertEquals(1, JSON.readTree(envelope).at("/data/items").size());
    }

    @Test
    void snapshotStatusesAreCompatibleWithCommonEnvelope() {
        when(port.readEquipment("EQP")).thenReturn(Optional.empty());
        assertEquals("EMPTY", envelope(snapshot(Map.of("eqp", "EQP"))).get("status").asString());
        assertEquals(0, envelope(snapshot(Map.of("eqp", "EQP"))).at("/data/items").size());
        var eqp = new UiEqp(1L, "EQP", 2, null, null, false, null, null, 0, 3, null, null, null, true, null, null, null, null);
        when(port.readEquipment("EQP")).thenReturn(Optional.of(new EquipmentFacts(eqp, null, List.of())));
        var root = envelope(snapshot(Map.of("eqp", "EQP")));
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals("publicProjection", root.at("/missingFields/0").asString());
        assertEquals("UNKNOWN", root.at("/data/items/0/values/lotStatus").asString());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"})
    void invalidRequiredEqpHasInputInvalidHttp(final String eqp) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("eqp", eqp);
        var result = snapshot(arguments);
        var response = assemble("tc.eqp.getOperationalSnapshot", result);
        assertEquals(AiToolResult.Status.FAILED, result.status());
        assertEquals(400, response.http());
        assertEquals("INPUT_INVALID", response.code());
        assertTrue(JSON.readTree(response.body()).get("data").isNull());
        verifyNoInteractions(port);
    }

    @Test
    void wrongArgumentTypesUnknownFieldsAndMissingRequiredAreRejected() {
        assertEquals(AiToolResult.Status.FAILED, snapshot(Map.of()).status());
        for (Map<String, Object> arguments : List.of(Map.<String, Object>of("eqp", 1), Map.<String, Object>of("unexpected", "EQP"))) {
            assertEquals(AiToolResult.Status.FAILED, snapshot(arguments).status());
            assertEquals(AiToolResult.Status.FAILED, models(arguments).status());
        }
        verifyNoInteractions(port);
    }

    @Test
    void modelReadRequiresEquipmentAndNoModelsIsEmpty() {
        var explicitNull = new HashMap<String, Object>();
        explicitNull.put("eqp", null);
        assertEquals(AiToolResult.Status.FAILED, models(Map.of()).status());
        assertEquals(AiToolResult.Status.FAILED, models(explicitNull).status());
        verifyNoInteractions(port);
        when(port.readModels("EQP")).thenReturn(List.of());
        assertEquals("EMPTY", envelope(models(Map.of("eqp", "EQP"))).get("status").asString());
    }

    @Test
    void modelProjectsNamesAndParametersButNotEmptyRows() {
        var parameters = List.of(new UiModelParam(8, 3, "P8", null, null, TIME), new UiModelParam(7, 3, null, "value", null, null));
        when(port.readModels("EQP")).thenReturn(List.of(new ModelFacts(model(3, null), parameters,
                List.of(new UiModelSecsMessage(12, 3, null, null, TIME), new UiModelSecsMessage(11, 3, "S1F1", null, null)),
                List.of(new UiModelSocketMessage(13, 3, null, null, TIME)),
                List.of(new UiModelMesMessage(14, 3, null, null, TIME)))));
        var result = models(Map.of("eqp", "EQP"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of("3", "3:model-parameter:8", "3:model-parameter:7", "3:secs-message:11"), result.items().stream().map(AiToolItem::ref).toList());
        assertEquals(Map.of("modelName", "fixture-model", "modelVersion", "v1", "status", "OPERATE"), result.items().getFirst().values());
        assertEquals(Map.of("row", Map.of("paramName", "P8")), result.items().get(1).values());
        assertEquals(Map.of("row", Map.of("paramValue", "value")), result.items().get(2).values());
        assertEquals(Map.of("row", Map.of("secsMsgName", "S1F1")), result.items().getLast().values());
        assertTrue(result.items().stream().allMatch(item -> item.time() == null && item.text().equals(APPROVED)));
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain("parent-ref", "detailType", "description");
        assertEquals(4, envelope(result).at("/data/items").size());
    }

    @Test
    void nullEnumsAndTimeStayNullAndFractionalSecondsStayExact() {
        var value = new UiModel(3, 4, null, null, null, null, null, null, null, null,
                OffsetDateTime.parse("2026-11-23T10:00:00.123456789+09:00"), null, null);
        var root = JSON.valueToTree(TcAiToolValues.model(value));
        assertTrue(root.get("status").isNull());
        assertTrue(root.get("commInterface").isNull());
        assertTrue(root.get("createdAt").isNull());
        assertEquals("2026-11-23T01:00:00.123456789Z", root.get("updatedAt").asString());
        when(port.readModels("EQP")).thenReturn(List.of(fact(value)));
        // 계약 필드(modelName)가 비어 있으면 공개할 값이 없어 원본 항목이 있어도 거절됩니다.
        var projected = models(Map.of("eqp", "EQP"));
        assertEquals(AiToolResult.Status.DENIED, projected.status());
        assertTrue(projected.items().isEmpty());
    }

    @Test
    void projectionKeepsOnlyCurrentModelVersionRows() {
        when(port.readModels("EQP")).thenReturn(List.of(fact(model(3, null))));
        assertEquals(List.of("3"), models(Map.of("eqp", "EQP")).items().stream().map(AiToolItem::ref).toList());
        when(port.readModels("EQP")).thenReturn(List.of(fact(model(9, null)), fact(model(3, null)), fact(model(2, null))));
        var result = models(Map.of("eqp", "EQP"));
        assertEquals(List.of("3"), result.items().stream().map(AiToolItem::ref).toList());
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
    }

    @Test
    void modelParameterRowsBeyondTheEnvelopeLimitAreReportedAsTruncated() {
        var rows = IntStream.rangeClosed(1, 120).mapToObj(i -> new UiModelParam(i, 3, "P" + i, "가".repeat(60), "설명", TIME)).toList();
        when(port.readModels("EQP")).thenReturn(List.of(new ModelFacts(model(3, null), rows, List.of(), List.of(), List.of())));
        var result = models(Map.of("eqp", "EQP"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(121, result.items().size());
        var root = envelope(result);
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals(100, root.at("/data/items").size());
        assertEquals("truncatedItems", root.at("/missingFields/0").asString());
        assertEquals(0, root.at("/retentionMeta/missingRanges").size());
        assertThat(root.toString()).doesNotContain("설명");
    }

    @Test
    void longParameterValueIsShortenedAndSecretNamedValueIsOmitted() {
        var longRow = new UiModelParam(1, 3, "P", "😀".repeat(4001), null, TIME);
        var secretRow = new UiModelParam(2, 3, "Password", "FAKE_SECRET_VALUE", null, TIME);
        when(port.readModels("EQP")).thenReturn(List.of(new ModelFacts(model(3, null), List.of(longRow, secretRow), List.of(), List.of(), List.of())));
        var root = envelope(models(Map.of("eqp", "EQP")));
        assertEquals("SUCCESS", root.get("status").asString());
        assertEquals("😀".repeat(1992) + "…(이하 생략)", root.at("/data/items/1/values/row/paramValue").asString());
        assertEquals("{\"paramName\":\"Password\"}", root.at("/data/items/2/values/row").toString());
        assertThat(root.toString()).doesNotContain("FAKE_SECRET_VALUE");
    }

    @Test
    void otherVersionDescriptionsAreDroppedBeforeTheEnvelopeLimit() {
        when(port.readModels("EQP")).thenReturn(IntStream.rangeClosed(1, 100)
                .mapToObj(i -> fact(model(i, "가".repeat(3600)))).toList());
        var result = models(Map.of("eqp", "EQP"));
        var response = assemble("tc.model.read", result);
        var root = JSON.readTree(response.body());
        assertTrue(response.body().length <= 1024 * 1024);
        assertEquals(1, root.at("/data/items").size());
        assertEquals("3", root.at("/data/items/0/ref").asString());
        assertEquals("PARTIAL", root.get("status").asString());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertThat(root.toString()).doesNotContain("가");
    }

    @Test
    void dbExceptionsAndLateResultsUseCommonDispatcherBoundaries() {
        when(port.readModels("EQP")).thenThrow(new IllegalStateException("시험 저장소 장애"));
        var clock = Clock.fixed(OBSERVED, ZoneOffset.UTC);
        try (var dispatcher = new AiToolDispatcher(clock, 8, 0, java.time.Duration.ofSeconds(60))) {
            var registration = configuration.tcAiModelRead();
            var failure = assertThrows(AiIdentityService.Failure.class, () -> dispatcher.execute(registration.handler(),
                    OBSERVED.plusSeconds(10), ignored -> call(registration.toolId(), Map.of("eqp", "EQP"))));
            assertEquals(503, failure.status());
            assertEquals("SOURCE_UNAVAILABLE", failure.code());
            var response = new AiToolEnvelopeAssembler().failure(identity(registration.toolId()), OBSERVED, failure.status(), failure.code());
            assertTrue(JSON.readTree(response.body()).get("data").isNull());
            var expired = assertThrows(AiIdentityService.Failure.class, () -> dispatcher.execute(registration.handler(),
                    OBSERVED, ignored -> call(registration.toolId(), Map.of("eqp", "EQP"))));
            assertEquals(504, expired.status());
        }
    }

    @Test
    void resultCompletedAfterDeadlineCannotBecomeSuccess() {
        var time = new AtomicReference<>(OBSERVED);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(ignored -> time.get());
        when(port.readModels("EQP")).thenAnswer(ignored -> {
            time.set(OBSERVED.plusSeconds(11));
            return List.of(fact(model(3, null)));
        });
        try (var dispatcher = new AiToolDispatcher(clock, 8, 0, java.time.Duration.ofSeconds(60))) {
            var registration = configuration.tcAiModelRead();
            var failure = assertThrows(AiIdentityService.Failure.class, () -> dispatcher.execute(registration.handler(),
                    OBSERVED.plusSeconds(10), ignored -> call(registration.toolId(), Map.of("eqp", "EQP"))));
            assertEquals(504, failure.status());
            assertEquals("TIMEOUT", failure.code());
            verify(port).readModels("EQP");
        }
    }

    @Test
    void explicitWebImportsAndConditionalGraphRegisterEveryTool() {
        assertThat(UiWebAdapterModuleConfiguration.class.getAnnotation(Import.class).value())
                .contains(TcAiIdentityResolver.class).contains(TcAiToolConfigurations.all());
        var runner = new ApplicationContextRunner().withUserConfiguration(TcAiToolConfigurations.all())
                .withUserConfiguration(TcAiIdentityResolver.class, TcAiReadService.class);
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TcAiReadService.class)
                .doesNotHaveBean(AiRequestIdentityResolver.class).doesNotHaveBean(AiToolRegistration.class));
        runner.withPropertyValues("nori.ai.integration.enabled=true")
                .withBean(EqpManagementService.class, () -> management)
                .withBean(TcAiReadPort.class, () -> port)
                .withBean(TcAiReadPort.RedisReads.class, () -> mock(TcAiReadPort.RedisReads.class))
                .withBean(SessionPort.class, () -> mock(SessionPort.class))
                .withBean(UserPort.class, () -> mock(UserPort.class))
                .withBean(PermissionPort.class, () -> mock(PermissionPort.class))
                .withBean(com.nori.tc.ui.core.port.db.TcAiApprovalPort.class, () -> mock(com.nori.tc.ui.core.port.db.TcAiApprovalPort.class))
                .withBean(com.nori.tc.ui.core.port.db.EqpQueryPort.class, () -> mock(com.nori.tc.ui.core.port.db.EqpQueryPort.class))
                .withBean(com.nori.tc.ui.core.service.ModelFlowQueryService.class, () -> mock(com.nori.tc.ui.core.service.ModelFlowQueryService.class))
                .withBean(UiAuthProperties.class, () -> new UiAuthProperties(8, 300, 30, 100, null, null, null, null, null, null, null, List.of()))
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(AiRequestIdentityResolver.class);
                    assertThat(context.getBeansOfType(AiToolRegistration.class).values().stream().map(AiToolRegistration::toolId))
                            .containsExactlyInAnyOrderElementsOf(Arrays.stream(TcAiPublicTool.values()).map(TcAiPublicTool::id).toList());
                });
    }

    @Test
    void registrationReusesManagementDetailAndProjectsOneItemPerEquipment() {
        var detail = registrationDetail(List.of(registrationParameter(81, "GAS_FLOW", "125 sccm")));
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(detail));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertTrue(result.missingFields().isEmpty());
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertEquals("PHOTO_001", item.ref());
            assertEquals(APPROVED, item.text());
            assertEquals(REGISTERED, item.values());
        });
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain("PHOTO_MODEL", "LINE_BASED", "MODBUS_TCP",
                "/logs/photo", "GAS_FLOW", "125 sccm", "등록 버전 설명", "LP01", "photo-gateway.jar", "photo-business.jar");
        var rawLines = TcAiToolValues.registration("PHOTO_001", detail, Map.of("eqp", "PHOTO_001"),
                        new TcAiReadService.RegistrationLine(TcAiReadService.LineStatus.UNASSIGNED, null))
                .stream().flatMap(item -> item.text().lines()).toList();
        assertThat(rawLines).contains(
                "T3 타임아웃 초(t3Timeout): 45", "T5 타임아웃 초(t5Timeout): 10", "T6 타임아웃 초(t6Timeout): 5",
                "T7 타임아웃 초(t7Timeout): 10", "T8 타임아웃 초(t8Timeout): 5", "링크 테스트 간격 초(linkTestInterval): 30",
                "하트비트 간격(heartbeatInterval): 20", "읽기 타임아웃(readTimeout): 31", "쓰기 타임아웃(writeTimeout): 32");
        assertRegistrationEnvelopeKeepsEveryItem(result);
        verify(management).getManageDetail("PHOTO_001");
        verifyNoMoreInteractions(management);
        verify(port, atLeastOnce()).readLine(2);
        verifyNoMoreInteractions(port);
    }

    @Test
    void appliedStateUsesExactVersionMatchAndAccountsForMissingEquipmentVersion() {
        assertEquals("적용 중", TcAiToolValues.appliedState("V1", "V1"));
        assertEquals("미적용", TcAiToolValues.appliedState("v1", "V1"));
        assertEquals("미적용", TcAiToolValues.appliedState("V1 ", "V1"));
        assertEquals("미적용", TcAiToolValues.appliedState(null, "V1"));
        for (String version : Arrays.asList(null, "", " \t")) {
            assertEquals("미적용(설비 적용 파라미터 버전 없음)", TcAiToolValues.appliedState("V1", version));
        }
    }

    @Test
    void appliedStateIsInsertedAfterVersionInACopyAndRequiresAnUnannotatedVersionedRow() {
        var original = new LinkedHashMap<String, Object>();
        original.put("paramName", "GAS_FLOW");
        original.put("paramVersion", "V1");
        original.put("paramValue", null);
        var row = TcAiToolValues.withAppliedState(original, "V1");
        assertInstanceOf(LinkedHashMap.class, row);
        assertNotSame(original, row);
        assertEquals(List.of("paramName", "paramVersion", "currentlyApplied", "paramValue"), List.copyOf(row.keySet()));
        assertEquals("적용 중", row.get("currentlyApplied"));
        assertEquals(List.of("paramName", "paramVersion", "paramValue"), List.copyOf(original.keySet()));
        var unchanged = new LinkedHashMap<>(row);
        unchanged.remove("currentlyApplied");
        assertEquals(original, unchanged);
        assertTrue(assertThrows(IllegalStateException.class,
                () -> TcAiToolValues.withAppliedState(Map.of(), "V1")).getMessage().contains("paramVersion"));
        assertTrue(assertThrows(IllegalStateException.class,
                () -> TcAiToolValues.withAppliedState(row, "V1")).getMessage().contains("currentlyApplied"));
    }

    @Test
    void registrationShowsAppliedStateOnBothParameterRowsAndVersionRows() {
        var detail = registrationDetail(List.of());
        String applied = detail.eqp().appliedParamVersion();
        String inactive = "26.11.23.0001";
        var parameters = List.of(registrationParameter(81, "GAS_FLOW", "125 sccm"),
                new UiEqpParam(82, 25, "GAS_FLOW", inactive, "100 sccm", null, null, TIME));
        var versions = List.of(detail.paramVersionMetas().getFirst(),
                new UiEqpParamVersion(92, 25, inactive, "이전 버전", TIME, TIME, null, null));
        var snapshot = new EqpManagementSnapshot(
                detail.eqp(), null, null, null, null, null, null, null, List.of(), parameters, versions, null, null);
        var items = TcAiToolValues.registration("PHOTO_001", snapshot, Map.of("eqp", "PHOTO_001"),
                new TcAiReadService.RegistrationLine(TcAiReadService.LineStatus.UNASSIGNED, null));
        for (var item : items) {
            switch (item.ref()) {
                case "PHOTO_001:parameter:81", "PHOTO_001:parameter-version:91" -> {
                    assertEquals("적용 중", item.values().get("currentlyApplied"));
                    assertThat(item.text().lines().toList()).containsSequence(
                            "버전(paramVersion): " + applied, "현재 적용 여부(currentlyApplied): 적용 중");
                }
                case "PHOTO_001:parameter:82", "PHOTO_001:parameter-version:92" -> {
                    assertEquals("미적용", item.values().get("currentlyApplied"));
                    assertThat(item.text().lines().toList()).containsSequence(
                            "버전(paramVersion): " + inactive, "현재 적용 여부(currentlyApplied): 미적용");
                }
                default -> assertFalse(item.values().containsKey("currentlyApplied"));
            }
        }
        assertThat(items.stream().map(AiToolItem::ref).toList()).contains(
                "PHOTO_001:parameter:81", "PHOTO_001:parameter:82",
                "PHOTO_001:parameter-version:91", "PHOTO_001:parameter-version:92");
    }

    @Test
    void registrationSucceedsWithoutLotsRuntimeStateOrOptionalSettings() {
        var detail = registrationDetail(List.of());
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(new EqpManagementSnapshot(
                detail.eqp(), null, null, null, null, null, null, null, List.of(), List.of(), List.of(), null, null)));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertTrue(result.missingFields().isEmpty());
        assertEquals(REGISTERED, result.items().getFirst().values());
        assertRegistrationEnvelopeKeepsEveryItem(result);
        verify(management).getManageDetail("PHOTO_001");
        verify(port, atLeastOnce()).readLine(2);
        verifyNoMoreInteractions(port);
    }

    @Test
    void registrationDoesNotExposeRuntimeConnectionOrLotFacts() {
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(registrationDetail(List.of())));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        for (String field : List.of("runtimeState", "connectionState", "controlState", "eqpState", "desiredState",
                "activeWorks", "currentLot", "lotStatus")) {
            assertTrue(registrationValues(result, field).isEmpty(), field);
            assertFalse(registrationText(result).contains("(" + field + ")"), field);
        }
        assertThat(registrationText(result)).doesNotContain("RUNTIME_ONLY_MARKER", "CONNECTION_ONLY_MARKER");
        verify(port, atLeastOnce()).readLine(2);
        verifyNoMoreInteractions(port);
    }

    @Test
    void registrationMissingEquipmentIsEmpty() {
        when(management.getManageDetail("MISSING_EQP")).thenReturn(Optional.empty());
        var result = registration(Map.of("eqp", "MISSING_EQP"));
        assertEquals(AiToolResult.Status.EMPTY, result.status());
        assertTrue(result.items().isEmpty());
        var response = assemble(REGISTRATION_TOOL, result);
        assertEquals(200, response.http());
        assertEquals("EMPTY", JSON.readTree(response.body()).get("status").asString());
        assertEquals(0, JSON.readTree(response.body()).at("/data/items").size());
        verify(management).getManageDetail("MISSING_EQP");
        verifyNoInteractions(port);
    }

    @ParameterizedTest
    @MethodSource("invalidRegistrationArguments")
    void registrationRejectsMissingBlankWrongTypeLongAndAdditionalArguments(Map<String, Object> arguments) {
        var result = registration(arguments);
        assertEquals(AiToolResult.Status.FAILED, result.status());
        assertTrue(result.items().isEmpty());
        var response = assemble(REGISTRATION_TOOL, result);
        assertEquals(400, response.http());
        assertEquals("INPUT_INVALID", response.code());
        assertTrue(JSON.readTree(response.body()).get("data").isNull());
        verifyNoInteractions(management, port);
    }

    @Test
    void registrationAcceptsThe64CharacterEqpBoundary() {
        for (String eqp : List.of("E".repeat(64), "설".repeat(64))) {
            var original = registrationDetail(List.of()).eqp();
            var equipment = new UiEqp(original.eqpKey(), eqp, original.lineKey(), original.commInterface(),
                    original.commMode(), original.isDev(), original.routePartition(), original.eqpIp(), original.eqpPort(),
                    original.modelVersionKey(), null, null, null, true, TIME, TIME, null, null);
            when(management.getManageDetail(eqp)).thenReturn(Optional.of(new EqpManagementSnapshot(
                    equipment, null, null, null, null, null, null, null, List.of(), List.of(), List.of(), null, null)));
            var result = registration(Map.of("eqp", eqp));
            assertEquals(AiToolResult.Status.SUCCESS, result.status());
            assertEquals(eqp, result.items().getFirst().ref());
            assertEquals(without(REGISTERED, "appliedParamVersion"), result.items().getFirst().values());
            verify(management).getManageDetail(eqp);
        }
        verify(port, atLeastOnce()).readLine(2);
        verifyNoMoreInteractions(port);
    }

    @Test
    void registrationLabelledTextIsReplacedByApprovedText() {
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(
                registrationDetail(List.of(registrationParameter(81, "GAS_FLOW", "125 sccm")))));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertFalse(result.items().isEmpty());
        for (AiToolItem item : result.items()) assertEquals(APPROVED, item.text());
        assertThat(registrationText(result)).doesNotContain("조회 조건", "(eqpId)", "(paramValue)", "파라미터 설명");
    }

    @Test
    void registrationParametersAreNotPublicFields() {
        var parameters = IntStream.rangeClosed(1, 24)
                .mapToObj(i -> registrationParameter(i, "FLOW_%02d".formatted(i), "값%02d-".formatted(i) + "가".repeat(220)))
                .toList();
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(registrationDetail(parameters)));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        assertEquals(List.of("PHOTO_001"), result.items().stream().map(AiToolItem::ref).toList());
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain("FLOW_01", "FLOW_24", "값01-");
        assertRegistrationEnvelopeKeepsEveryItem(result);
    }

    @Test
    void registrationLongParameterValueNeverReachesTheEnvelope() {
        String value = "힣".repeat(2200) + "똠".repeat(2200) + "쀍".repeat(2200);
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(
                registrationDetail(List.of(registrationParameter(81, "LONG_PARAMETER", value)))));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        String envelope = new String(assemble(REGISTRATION_TOOL, result).body(), StandardCharsets.UTF_8);
        assertThat(envelope).doesNotContain("LONG_PARAMETER", "힣", "똠", "쀍");
        assertRegistrationEnvelopeKeepsEveryItem(result);
    }

    @Test
    void registrationPagesRepeatOnlyTheColumnRowLabelWhenSplittingALongCell() {
        String header = "[등록 시험]\n조회 조건 > 설비(eqp): EQP";
        String rowLabel = "진행 작업 1: ";
        String cell = "X: " + "가".repeat(4100);
        var values = Map.<String, Object>of("activeWorks", List.of(Map.of("description", cell)));
        var items = new ArrayList<AiToolItem>();
        TcAiToolValues.registrationSection(items, "fixture", "등록 시험", Map.of("eqp", "EQP"), values);
        int firstCellLength = 4000 - header.length() - 1 - rowLabel.length();
        assertEquals(List.of("fixture", "fixture:part:2", "fixture:part:3"), items.stream().map(AiToolItem::ref).toList());
        assertEquals(List.of(header + "\n진행 작업(activeWorks): 1건\n진행 작업 열: 설명(description)",
                        header + "\n" + rowLabel + cell.substring(0, firstCellLength),
                        header + "\n" + rowLabel + cell.substring(firstCellLength)),
                items.stream().map(AiToolItem::text).toList());
        assertEquals(values, items.getFirst().values());
        assertEquals(Map.of(), items.get(1).values());
        assertEquals(Map.of(), items.get(2).values());
    }

    @Test
    void registrationOmitsSecretNamedParameterValuesAndJarBinaryPayloads() {
        var secrets = List.of("PASSWORD_ONLY_MARKER", "TOKEN_ONLY_MARKER", "PRIVATE_KEY_ONLY_MARKER",
                "JAR_PRIVATE_CONTENT_MARKER");
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(registrationDetail(List.of(
                registrationParameter(81, "password", secrets.get(0)),
                registrationParameter(82, "api_token", secrets.get(1)),
                registrationParameter(83, "private_key", secrets.get(2)),
                registrationParameter(84, "GAS_FLOW", "125 sccm")))));
        var result = registration(Map.of("eqp", "PHOTO_001"));
        assertEquals(AiToolResult.Status.SUCCESS, result.status());
        String output = JSON.writeValueAsString(result.items());
        for (String secret : secrets) {
            assertThat(output).doesNotContain(secret, Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8)));
        }
        assertTrue(registrationValues(result, "jarFile").isEmpty());
        assertEquals(REGISTERED, result.items().getFirst().values());
        String envelope = new String(assemble(REGISTRATION_TOOL, result).body(), StandardCharsets.UTF_8);
        for (String secret : secrets) assertFalse(envelope.contains(secret));
    }

    @Test
    void projectionAlwaysOnWithoutRegistrationRevisionProperty() {
        when(management.getManageDetail("PHOTO_001")).thenReturn(Optional.of(registrationDetail(List.of())));
        // 판본 속성이 없는 컨텍스트에서도 계약 밖 필드와 차단 필드(eqpIp)가 응답에서 빠집니다.
        var result = registration(Map.of("eqp", "PHOTO_001"), new TcAiVisibleApprovals(Set.of("eqpIp"), null));
        assertEquals(AiToolResult.Status.PARTIAL, result.status());
        assertEquals(List.of("publicProjection"), result.missingFields());
        assertThat(result.items()).singleElement().satisfies(item -> {
            assertEquals("PHOTO_001", item.ref());
            assertEquals(without(REGISTERED, "eqpIp"), item.values());
        });
        assertThat(JSON.writeValueAsString(result.items())).doesNotContain("10.0.0.25", "PHOTO_MODEL", "eqpIp");
    }

    private AiToolResult registration(Map<String, Object> arguments) {
        return registration(arguments, new TcAiVisibleApprovals(Set.of(), null));
    }

    private AiToolResult registration(Map<String, Object> arguments, TcAiApprovalPort approvals) {
        var result = new AtomicReference<AiToolResult>();
        new ApplicationContextRunner().withUserConfiguration(TcAiToolConfiguration.class)
                .withBean(UserPort.class, () -> mock(UserPort.class))
                .withBean(PermissionPort.class, () -> mock(PermissionPort.class))
                .withBean(TcAiApprovalPort.class, () -> approvals)
                .withBean(com.nori.tc.ui.core.port.db.EqpQueryPort.class, () -> mock(com.nori.tc.ui.core.port.db.EqpQueryPort.class))
                .withBean(com.nori.tc.ui.core.service.ModelFlowQueryService.class, () -> mock(com.nori.tc.ui.core.service.ModelFlowQueryService.class))
                .withPropertyValues("nori.ai.integration.enabled=true")
                .withBean(TcAiReadService.class, () -> new TcAiReadService(port, mock(TcAiReadPort.RedisReads.class)))
                .withBean(EqpManagementService.class, () -> management)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var registrations = context.getBeansOfType(AiToolRegistration.class).values();
                    assertThat(registrations.stream().map(AiToolRegistration::toolId).toList()).contains(REGISTRATION_TOOL);
                    var registration = registrations.stream().filter(tool -> tool.toolId().equals(REGISTRATION_TOOL))
                            .findFirst().orElseThrow();
                    var now = Instant.now();
                    result.set(registration.handler().handle(new AiToolCall("TC", "fixture-job", REGISTRATION_TOOL,
                            "7", Set.of("EQP_READ"), arguments, List.of(), now.plusSeconds(10), now)));
                });
        return result.get();
    }

    private static java.util.stream.Stream<Map<String, Object>> invalidRegistrationArguments() {
        Map<String, Object> explicitNull = new HashMap<>();
        explicitNull.put("eqp", null);
        return java.util.stream.Stream.of(Map.<String, Object>of(), explicitNull,
                Map.of("eqp", ""), Map.of("eqp", " \t\n"), Map.of("eqp", "E".repeat(65)),
                Map.of("eqp", "설".repeat(65)), Map.of("eqp", 25), Map.of("eqp", true),
                Map.of("eqp", List.of("PHOTO_001")), Map.of("eqp", Map.of("id", "PHOTO_001")),
                Map.of("unexpected", "PHOTO_001"), Map.of("eqp", "PHOTO_001", "unexpected", "value"),
                Map.of("eqp", "PHOTO_001", "from", OBSERVED.toString()));
    }

    private static EqpManagementSnapshot registrationDetail(List<UiEqpParam> parameters) {
        var eqp = new UiEqp(25L, "PHOTO_001", 2, UiProtocolType.SECS, "ACTIVE", false, 1, "10.0.0.25", 5000,
                3, "26.11.24.0001", 51L, 52L, true, TIME, TIME, "fixture-creator", "fixture-updater");
        var model = new UiModel(3, 4, "PHOTO_MODEL", "parent-ref", "v3", UiProtocolType.SECS,
                UiModelStatus.OPERATE, "모델 설명", "fixture-maker", TIME, TIME, "fixture-creator", "fixture-updater");
        byte[] jar = "JAR_PRIVATE_CONTENT_MARKER".getBytes(StandardCharsets.UTF_8);
        return new EqpManagementSnapshot(eqp, model,
                new UiEqpHsms(25, 101, 45, 10, 5, 10, 5, true, 30, 1048576L, TIME, TIME),
                new UiEqpSocket(25, "LINE_BASED", "UTF-8", true, 20, 31, 32, 65536, true, TIME, TIME),
                new UiEqpPlc(25, "MODBUS_TCP", "TCP", 7, 1500, 4, List.of("READ_STATUS"), 6, TIME, TIME),
                new UiEqpLogPolicy(25, UiLogLevel.DEBUG, 14, "/logs/photo", TIME),
                new UiEqpRuntimeState(25, UiControlState.REMOTE, UiEqpState.RUN, "RUNTIME_ONLY_MARKER", TIME, null, null, TIME),
                "CONNECTION_ONLY_MARKER",
                List.of(new UiEqpPortStatus(71, 25, "LP01", UiPortType.LOAD_PORT, "READY", null, null, null, TIME)),
                parameters, List.of(new UiEqpParamVersion(91, 25, "26.11.24.0001", "등록 버전 설명", TIME, TIME, "fixture-creator", "fixture-updater")),
                new UiGatewayJar(51, "photo-gateway.jar", jar, TIME, TIME, "fixture-creator", "fixture-updater"),
                new UiBusinessJar(52, "photo-business.jar", jar, TIME, TIME, "fixture-creator", "fixture-updater"));
    }

    private static UiEqpParam registrationParameter(long key, String name, String value) {
        return new UiEqpParam(key, 25, name, "26.11.24.0001", value, "파라미터 설명", "fixture-creator", TIME);
    }

    private static Map<String, Object> without(Map<String, Object> values, String key) {
        var copy = new HashMap<>(values);
        copy.remove(key);
        return copy;
    }

    private static String registrationText(AiToolResult result) {
        return String.join("\n", result.items().stream().map(AiToolItem::text).toList());
    }

    private static List<JsonNode> registrationValues(AiToolResult result, String field) {
        var values = new ArrayList<JsonNode>();
        result.items().forEach(item -> collectRegistrationValues(tree(item), field, values));
        return values;
    }

    private static void collectRegistrationValues(JsonNode node, String field, List<JsonNode> values) {
        if (node.isObject()) {
            node.properties().forEach(entry -> {
                if (entry.getKey().equals(field)) values.add(entry.getValue());
                collectRegistrationValues(entry.getValue(), field, values);
            });
        } else if (node.isArray()) node.forEach(child -> collectRegistrationValues(child, field, values));
    }

    private static void assertRegistrationEnvelopeKeepsEveryItem(AiToolResult result) {
        assertFalse(result.items().isEmpty());
        assertTrue(result.items().stream().allMatch(item -> item.text().codePointCount(0, item.text().length()) <= 4000));
        var response = assemble(REGISTRATION_TOOL, result);
        assertEquals(200, response.http());
        var root = JSON.readTree(response.body());
        assertEquals("SUCCESS", root.get("status").asString());
        assertEquals(result.items().size(), root.at("/data/items").size());
        assertEquals(0, root.get("missingFields").size());
        for (int index = 0; index < result.items().size(); index++) {
            assertEquals(result.items().get(index).ref(), root.at("/data/items/" + index + "/ref").asString());
            assertEquals(result.items().get(index).text(), root.at("/data/items/" + index + "/text").asString());
        }
    }

    private AiToolResult snapshot(Map<String, Object> arguments) {
        return configuration.tcAiOperationalSnapshot().handler().handle(call("tc.eqp.getOperationalSnapshot", arguments));
    }
    private AiToolResult models(Map<String, Object> arguments) {
        return configuration.tcAiModelRead().handler().handle(call("tc.model.read", arguments));
    }
    private static AiToolCall call(String tool, Map<String, Object> arguments) {
        return new AiToolCall("TC", "fixture-job", tool, "7", Set.of("EQP_READ", "MODEL_READ"), arguments,
                List.of(new AiToolCall.Target("eqp", "unrelated-reference")), OBSERVED.plusSeconds(10), OBSERVED);
    }
    private static AiToolEnvelopeAssembler.Identity identity(String tool) {
        return new AiToolEnvelopeAssembler.Identity("1", "TC", "fixture-job", tool);
    }
    private static AiToolEnvelopeAssembler.Response assemble(String tool, AiToolResult result) {
        return new AiToolEnvelopeAssembler().assemble(identity(tool), OBSERVED, result);
    }
    private static JsonNode envelope(AiToolResult result) {
        return JSON.readTree(assemble("tc.model.read", result).body());
    }
    private static JsonNode tree(AiToolItem item) {
        return JSON.valueToTree(item.values());
    }
    private static UiModel model(long key, String description) {
        return new UiModel(key, 4, "fixture-model", "parent-ref", "v1", UiProtocolType.SOCKET, UiModelStatus.OPERATE,
                description, null, TIME, TIME, null, null);
    }
    private static ModelFacts fact(UiModel model) {
        return new ModelFacts(model, List.of(), List.of(), List.of(), List.of());
    }
}
