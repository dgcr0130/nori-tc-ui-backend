package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.ModelChange.Op;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.EditState;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.MatchedBy;
import com.nori.tc.ui.core.modelchange.ModelChangePreview.Cell;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.PlcProblem;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.ModelFlowCommandPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserAccount;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.eqp.UiEqp;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelMdf;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import com.nori.tc.ui.domain.model.UiModelParam;
import com.nori.tc.ui.domain.model.UiModelPlcGroup;
import com.nori.tc.ui.domain.model.UiModelSocketMessage;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 변경안의 검사, 미리보기와 경고를 확인합니다. 실제 저장과 잠금은 DB 어댑터의 PostgreSQL 시험이 확인합니다. */
class ModelProposalServiceTest {
    private static final String MODEL = "DEMO_MODEL";
    private static final long KEY = 11;
    private static final OffsetDateTime TIME = OffsetDateTime.parse("2026-12-25T00:00:00Z");
    private final ModelProposalPort proposals = mock(ModelProposalPort.class);
    private final ModelCrudPort models = mock(ModelCrudPort.class);
    private final ModelDetailQueryPort details = mock(ModelDetailQueryPort.class);
    private final ModelDetailCommandPort detailCommands = mock(ModelDetailCommandPort.class);
    private final ModelFlowCommandPort flowCommands = mock(ModelFlowCommandPort.class);
    private final ModelRootCommandPort roots = mock(ModelRootCommandPort.class);
    private final ModelBranchCommandPort branches = mock(ModelBranchCommandPort.class);
    private final EqpQueryPort equipment = mock(EqpQueryPort.class);
    private final UserPort users = mock(UserPort.class);
    private final ModelProposalService service =
            new ModelProposalService(proposals, models, details, detailCommands, flowCommands, roots, branches, equipment, users);

    @BeforeEach
    void model() {
        when(users.findByUserPk(7)).thenReturn(Optional.of(new UiUserAccount(7, "kim", "시험", "unused", UiUserStatus.ACTIVE, null)));
        when(proposals.insert(any())).thenAnswer(call -> call.getArgument(0));
        current(version("26.07.09.0000", UiProtocolType.SOCKET, UiModelStatus.DEVELOP, "ROOT", "lee"));
        when(details.findParamsByModelVersionKey(KEY)).thenReturn(List.of(parameter(1, "PORTCOUNT", "4", "포트 수"), parameter(2, "EMPTY", null, null)));
        when(details.findSocketMessagesByModelVersionKey(KEY)).thenReturn(List.of(new UiModelSocketMessage(1, KEY, "WO_TEST", "시험", TIME)));
        when(details.findMessageFlowsByModelVersionKey(KEY)).thenReturn(List.of(flow(1, "WORK_IN", "WO_TEST"), flow(2, "WORK_OUT", "WO_TEST")));
    }

    @Test
    void acceptedChangesKeepTheValuesBeforeAndAfter() {
        var proposal = accepted("""
                [{"op":"SET","node":"model-parameter","name":" PORTCOUNT ","workflowName":null,"type":null,"like":null,"cells":{"value":" 30 ","description":"포트 수"}},
                 {"op":"ADD","node":"model-parameter","name":"새 이름/#1","workflowName":null,"type":null,"like":null,"cells":{"value":"1"}},
                 {"op":"REMOVE","node":"socket-message","name":"WO_TEST","workflowName":null,"type":null,"like":null,"cells":{}}]""");
        assertEquals(List.of(
                new ModelChangePreview(Op.SET, "model-parameter", "PORTCOUNT", null, null, List.of(new Cell("value", "4", "30"))),
                new ModelChangePreview(Op.ADD, "model-parameter", "새 이름/#1", null, null, List.of(new Cell("value", null, "1"), new Cell("description", null, null))),
                new ModelChangePreview(Op.REMOVE, "socket-message", "WO_TEST", null, null, List.of(new Cell("description", "시험", null)))),
                proposal.preview());
        assertEquals(ModelProposal.Status.PENDING, proposal.status());
        assertEquals(Duration.ofHours(24), Duration.between(proposal.createdAt(), proposal.expiresAt()));
        assertEquals(List.of(7L, "kim", MODEL, KEY, "26.07.09.0000", false, "EDIT_MODEL"), List.of(proposal.proposerPk(), proposal.proposerId(),
                proposal.modelName(), proposal.baseVersionKey(), proposal.baseVersion(), proposal.baseIsEdit(), proposal.kind()));
        assertEquals(List.of("지우려는 socket-message 'WO_TEST' 메시지를 쓰는 Flow가 있습니다. 업무 WORK_IN, WORK_OUT의 Flow를 함께 확인해 주세요."),
                proposal.warnings());
        verifyNoInteractions(detailCommands, flowCommands, branches);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            ADD    | socket-message  | WO_TEST   | {}                     | socket-message에 'WO_TEST' 이름이 이미 있습니다.
            SET    | model-parameter | NONE      | {"value":"1"}          | model-parameter에 'NONE' 이름이 없습니다.
            REMOVE | mes-message     | NONE      | {}                     | mes-message에 'NONE' 이름이 없습니다.
            SET    | model-parameter | portcount | {"value":"1"}          | model-parameter에 'portcount' 이름이 없습니다.
            SET    | model-parameter | PORTCOUNT | {"value":"4"}          | model-parameter 'PORTCOUNT' 값은 바뀌는 것이 없습니다.
            SET    | model-parameter | EMPTY     | {"value":" "}          | model-parameter 'EMPTY' 값은 바뀌는 것이 없습니다.
            SET    | model-parameter | PORTCOUNT | {}                     | model-parameter 'PORTCOUNT' 값은 바뀌는 것이 없습니다.
            ADD    | secs-message    | S1F1      | {}                     | 이 모델의 통신 방식(SOCKET)에는 secs-message 종류가 없습니다.
            ADD    | workflow        | A         | {}                     | 1번째 변경에 workflow 업무 이름(workflowName)이 없습니다.
            ADD    | plc-group       | A         | {}                     | 이 모델의 통신 방식(SOCKET)에는 plc-group 종류가 없습니다.
            ADD    | table           | A         | {}                     | 1번째 변경의 종류를 알 수 없습니다.
            MOVE   | model-parameter | A         | {}                     | 1번째 변경의 동작은 추가(ADD), 수정(SET), 삭제(REMOVE) 가운데 하나여야 합니다.
            ADD    | model-parameter | ' '       | {}                     | 1번째 변경에 model-parameter 이름이 없습니다.
            ADD    | model-parameter | A\\nB     | {}                     | 1번째 변경의 model-parameter 이름에 쓸 수 없는 글자가 있습니다.
            ADD    | model-parameter | A         | {"value":"a\\u0000b"}  | model-parameter 'A'의 value 값에 쓸 수 없는 글자가 있습니다.
            ADD    | model-parameter | A         | {"value":3}            | model-parameter 'A'의 value 값은 글자여야 합니다.
            ADD    | socket-message  | A         | {"value":"3"}          | socket-message 'A'에 없는 칸입니다. 쓸 수 있는 칸: description
            REMOVE | model-parameter | PORTCOUNT | {"value":"4"}          | model-parameter 'PORTCOUNT' 삭제에는 값을 적을 수 없습니다.
            """)
    void changeThatCannotBeSavedIsRejectedWithItsReason(String op, String node, String name, String cells, String problem) {
        assertEquals(List.of(problem), rejected("[" + change(op, node, name, cells) + "]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{", "[1,]", "[{\"op\":\"ADD\",\"op\":\"SET\"}]"})
    void textThatIsNotTheContractJsonIsRejected(String changes) {
        assertEquals(1, rejected(changes).size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"workflowName", "type", "like"})
    void fieldsThatThisKindDoesNotUseMustBeEmpty(String field) {
        String change = change("SET", "model-parameter", "PORTCOUNT", "{\"value\":\"5\"}");
        assertEquals(List.of(switch (field) {
            case "workflowName" -> "1번째 변경에 workflowName을 쓸 수 없습니다. workflow와 plc-register에만 씁니다.";
            case "type" -> "1번째 변경에 종류(type)를 쓸 수 없습니다. 종류는 variableides에만 씁니다.";
            default -> "model-parameter 'PORTCOUNT'에는 본뜰 행을 적을 수 없습니다. 본뜨기는 추가할 때만 됩니다.";
        }), rejected("[" + change.replace("\"" + field + "\":null", "\"" + field + "\":\"X\"") + "]"));
        assertEquals(List.of("1번째 변경의 칸이 올바르지 않습니다."), rejected("[" + change.replace("\"" + field + "\":null,", "") + "]"));
        assertEquals(List.of("1번째 변경의 칸이 올바르지 않습니다."), rejected("[" + change.replace("\"op\"", "\"extra\":1,\"op\"") + "]"));
    }

    @Test
    void oneToEightDifferentChangesAreAccepted() {
        assertEquals(8, accepted(additions(8)).changes().size());
        assertEquals(List.of("한 번에 8개까지 바꿀 수 있습니다. 9개를 나눠서 요청해 주세요."), rejected(additions(9)));
        assertEquals(List.of("바꿀 내용이 없습니다. 한 번에 1개부터 8개까지 바꿀 수 있습니다."), rejected("[]"));
        assertEquals(List.of("바꿀 내용이 없습니다. 한 번에 1개부터 8개까지 바꿀 수 있습니다."), rejected("{}"));
        String twice = change("SET", "model-parameter", "PORTCOUNT", "{\"value\":\"5\"}") + "," + change("REMOVE", "model-parameter", "PORTCOUNT", "{}");
        assertEquals(List.of("model-parameter 'PORTCOUNT' 변경이 두 번 들어 있습니다. 하나로 합쳐 주세요."), rejected("[" + twice + "]"));
    }

    @Test
    void lengthsUpToTheColumnSizeAreAccepted() {
        assertEquals("가".repeat(2000), accepted("[" + change("ADD", "model-parameter", "A".repeat(1000),
                "{\"value\":\"" + "가".repeat(2000) + "\"}") + "]").changes().getFirst().cells().get("value"));
        for (String change : List.of(change("ADD", "model-parameter", "A".repeat(1001), "{}"),
                change("ADD", "model-parameter", "A", "{\"description\":\"" + "가".repeat(2001) + "\"}"))) {
            var problems = rejected("[" + change + "]");
            assertEquals(1, problems.size());
            assertTrue(problems.getFirst().contains("너무 깁니다"), problems.getFirst());
            assertTrue(problems.getFirst().length() <= 256);
        }
    }

    @Test
    void everyProblemIsReportedAtOnce() {
        assertEquals(2, rejected("[" + change("SET", "model-parameter", "X", "{\"value\":\"1\"}") + ","
                + change("ADD", "socket-message", "WO_TEST", "{}") + "]").size());
    }

    @ParameterizedTest
    @CsvSource({"EDIT, DEVELOP, ROOT, kim, MINE", "EDIT, DEVELOP, ROOT, lee, OTHER", "EDIT, DEVELOP, ROOT, , MINE", "26.01, DEVELOP, ROOT, lee, NONE",
            "26.01, DEPRECATED, ROOT, lee, DEPRECATED", "26.01, OPERATE, , lee, ROOT_ONLY"})
    void onlyAModelThatThisUserCanEditIsAccepted(String version, UiModelStatus status, String parent, String owner, EditState state) {
        current(version(version, UiProtocolType.SOCKET, status, parent, owner));
        var context = service.read(MODEL, 7).orElseThrow();
        assertEquals(state, context.editState());
        assertEquals(state == EditState.OTHER ? owner : null, context.editOwner());
        var answer = propose("[" + change("SET", "model-parameter", "PORTCOUNT", "{\"value\":\"5\"}") + "]");
        if (state == EditState.MINE || state == EditState.NONE) {
            assertEquals(state == EditState.MINE, answer.proposal().baseIsEdit());
        } else {
            assertNull(answer.proposal());
            assertEquals(1, answer.problems().size());
            verify(proposals, never()).insert(any());
        }
    }

    @Test
    void equipmentNameIsUsedOnlyWhenNoModelHasThatName() {
        when(equipment.findByEqpId("ETC_001")).thenReturn(Optional.of(equipment("ETC_001")));
        var linked = version("26.07.08.0000", UiProtocolType.SOCKET, UiModelStatus.DEVELOP, "ROOT", "lee");
        when(models.findByModelVersionKey(5)).thenReturn(Optional.of(linked));
        var context = service.read("ETC_001", 7).orElseThrow();
        assertEquals(MatchedBy.EQUIPMENT, context.matchedBy());
        assertEquals(MODEL, context.version().modelName());
        assertEquals(MatchedBy.MODEL_NAME, service.read(MODEL, 7).orElseThrow().matchedBy());
        assertTrue(service.read("NONE", 7).isEmpty());
        assertTrue(service.propose("job", 7, "NONE", "[]").isEmpty());
    }

    @Test
    void sameJobAndSameChangesReturnTheFirstProposal() {
        String changes = "[" + change("SET", "model-parameter", "PORTCOUNT", "{\"value\":\"5\"}") + "]";
        var first = accepted(changes);
        when(proposals.findByJob("job", first.changesDigest())).thenReturn(Optional.of(first));
        assertSame(first, accepted(changes.replace(",", " , ")));
        assertNotEquals(first.changesDigest(), accepted(changes.replace("\"5\"", "\"6\"")).changesDigest());
    }

    @Test
    void warningsNameTheEquipmentAndTheMissingFlow() {
        current(version("EDIT", UiProtocolType.SOCKET, UiModelStatus.DEVELOP, "ROOT", "kim"));
        when(equipment.findEqpIdsByModelVersionKey(KEY)).thenReturn(List.of("CLN_001", "CLN_002"));
        assertEquals(List.of("이 편집본을 쓰고 있는 개발 설비가 있습니다: CLN_001, CLN_002. 업무 서버가 이 모델을 다시 읽으면 바뀐 내용이 그 설비에 적용됩니다.",
                        "새 socket-message 'NEW' 메시지를 처리하는 Flow가 없습니다. Flow를 만들기 전에는 이 메시지를 받아도 처리하지 않습니다."),
                accepted("[" + change("ADD", "socket-message", "NEW", "{}") + "," + change("ADD", "mes-message", "OUT", "{}") + "]").warnings());

        String longName = "긴".repeat(900);
        when(details.findMessageFlowsByModelVersionKey(KEY)).thenReturn(IntStream.range(0, 50).mapToObj(index -> flow(index, longName + index, "WO_TEST")).toList());
        when(equipment.findEqpIdsByModelVersionKey(KEY)).thenReturn(IntStream.range(0, 200).mapToObj(index -> "E".repeat(60) + index).toList());
        var warnings = accepted("[" + change("REMOVE", "socket-message", "WO_TEST", "{}") + "]").warnings();
        assertEquals(2, warnings.size());
        warnings.forEach(warning -> assertTrue(warning.codePointCount(0, warning.length()) <= 256, warning));
    }

    @Test
    void plcRulesOfTheScreenNameTheGroupAndTheRegister() {
        current(version("EDIT", UiProtocolType.PLC, UiModelStatus.DEVELOP, "ROOT", "kim"));
        when(details.findPlcGroupsByModelVersionKey(KEY)).thenReturn(List.of(new UiModelPlcGroup(1, KEY, "STATUS", "COIL", 0, 8, null, 1000, null, TIME)));
        when(detailCommands.findPlcProblems(any(), any())).thenReturn(List.of(new PlcProblem("STATUS", null, "이유 하나"), new PlcProblem("STATUS", "V", "이유 둘")));
        assertEquals(List.of("plc-group 'STATUS': 이유 하나", "plc-register 'STATUS / V': 이유 둘"),
                rejected("[" + change("SET", "plc-group", "STATUS", "{\"readCount\":\"9\"}") + "]"));
        when(detailCommands.findPlcProblems(any(), any())).thenReturn(IntStream.range(0, 60).mapToObj(index -> new PlcProblem("STATUS", "V" + index, "이유")).toList());
        var problems = rejected("[" + change("SET", "plc-group", "STATUS", "{\"readCount\":\"9\"}") + "]");
        assertEquals(51, problems.size());
        assertEquals("PLC 규칙에 어긋난 곳이 10곳 더 있습니다.", problems.getLast());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {                                                                                                       | 새 모델 요청의 형식이 올바르지 않습니다.
            []                                                                                                      | 새 모델 요청에는 changes, commInterface, copyFrom, copyVersion, maker, suffix 칸이 빠짐없이 있어야 하고 다른 칸은 없어야 합니다.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":null,"changes":[]}                      | 새 모델 요청에는 changes, commInterface, copyFrom, copyVersion, maker, suffix 칸이 빠짐없이 있어야 하고 다른 칸은 없어야 합니다.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":[],"x":1} | 새 모델 요청에는 changes, commInterface, copyFrom, copyVersion, maker, suffix 칸이 빠짐없이 있어야 하고 다른 칸은 없어야 합니다.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":null} | changes 값은 JSON 배열이어야 합니다. 바꿀 것이 없으면 빈 배열로 적어 주세요.
            {"commInterface":"HTTP","maker":null,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":[]}     | 통신 방식(commInterface)은 SECS, SOCKET, PLC 가운데 하나여야 합니다.
            {"commInterface":"SOCKET","maker":1,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":[]}      | maker 값은 글자이거나 null이어야 합니다.
            {"commInterface":"SOCKET","maker":"123456789012345678901234567890123","suffix":null,"copyFrom":null,"copyVersion":null,"changes":[]} | 제조사(maker)가 너무 깁니다. 32자까지 쓸 수 있습니다.
            {"commInterface":"SOCKET","maker":null,"suffix":"A\\nB","copyFrom":null,"copyVersion":null,"changes":[]} | suffix 값에 쓸 수 없는 글자가 있습니다.
            {"commInterface":null,"maker":null,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":[]}       | 새 모델의 통신 방식(commInterface)을 SECS, SOCKET, PLC 가운데 하나로 적어 주세요.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":null,"copyVersion":"EDIT","changes":[]} | 본뜰 모델(copyFrom) 없이 버전(copyVersion)만 적을 수 없습니다.
            {"commInterface":"SECS","maker":null,"suffix":null,"copyFrom":"DEMO_MODEL","copyVersion":null,"changes":[]} | 통신 방식이 다른 모델은 본뜰 수 없습니다. 만들 모델은 SECS, 본뜰 모델은 SOCKET입니다.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":"NONE","copyVersion":null,"changes":[]} | 본뜰 모델 'NONE'을(를) 찾을 수 없습니다.
            {"commInterface":"SOCKET","maker":null,"suffix":null,"copyFrom":null,"copyVersion":null,"changes":[{}]} | 1번째 변경의 칸이 올바르지 않습니다.
            """)
    void newModelThatCannotBeMadeIsRejectedWithItsReason(String spec, String problem) {
        var saved = proposals.findCurrentVersion(MODEL);
        when(proposals.findLatestSavedVersion(MODEL)).thenReturn(saved);
        var answer = service.proposeNew("job", 7, "NEW_MODEL", spec, true);
        assertNull(answer.proposal());
        assertEquals(List.of(problem), answer.problems());
        verify(proposals, never()).insert(any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"commInterface":"SECS","maker":null,"suffix":null}  | 루트 모델의 통신 방식은 SOCKET입니다. 다른 통신 방식(SECS)의 브랜치는 만들 수 없습니다.
            {"commInterface":null,"maker":"X","suffix":null}     | 이미 있는 루트의 제조사는 바꿀 수 없습니다. maker를 null로 적어 주세요.
            """)
    void branchFollowsItsRoot(String spec, String problem) {
        current(version("26.07.09.0000", UiProtocolType.SOCKET, UiModelStatus.OPERATE, null, "lee"));
        var saved = proposals.findCurrentVersion(MODEL);
        when(proposals.findLatestSavedVersion(MODEL)).thenReturn(saved);
        assertEquals(List.of(problem), service.proposeNew("job", 7, MODEL, spec.replace("}", ",\"copyFrom\":null,\"copyVersion\":null,\"changes\":[]}"), true).problems());
    }

    @Test
    void newModelNameMustFitTheColumn() {
        String spec = "{\"commInterface\":\"SOCKET\",\"maker\":null,\"suffix\":\"%s\",\"copyFrom\":null,\"copyVersion\":null,\"changes\":[]}";
        // 루트 R, 밑줄 두 개, 사용자 kim을 뺀 나머지가 suffix입니다.
        assertEquals(1000, service.proposeNew("job", 7, "R", spec.formatted("S".repeat(994)), true).proposal().modelName().length());
        assertEquals(List.of("새 브랜치의 이름이 너무 깁니다. 1000자까지 쓸 수 있습니다."), service.proposeNew("job", 7, "R", spec.formatted("S".repeat(995)), true).problems());
    }

    @Test
    void digestDependsOnContentOnly() {
        String digest = ModelContent.load(details, KEY).digest();
        when(details.findParamsByModelVersionKey(KEY)).thenReturn(List.of(
                new UiModelParam(92, 12, "EMPTY", null, null, TIME.plusDays(3)), new UiModelParam(91, 12, "PORTCOUNT", "4", "포트 수", null)));
        assertEquals(digest, ModelContent.load(details, KEY).digest());
        when(details.findFlowDcopItemNamesByModelVersionKey(KEY)).thenReturn(Map.of(1L, List.of("ITEM")));
        assertNotEquals(digest, ModelContent.load(details, KEY).digest());
        when(details.findFlowDcopItemNamesByModelVersionKey(KEY)).thenReturn(Map.of());
        when(details.findMdfByModelVersionKey(KEY)).thenReturn(Optional.of(new UiModelMdf(1, KEY, "MDF", new byte[] {1}, TIME)));
        assertNotEquals(digest, ModelContent.load(details, KEY).digest());
        when(details.findMdfByModelVersionKey(anyLong())).thenReturn(Optional.empty());
        assertEquals(digest, ModelContent.load(details, KEY).digest());
    }

    private void current(UiModel version) { when(proposals.findCurrentVersion(MODEL)).thenReturn(Optional.of(version)); }

    private ModelProposalAnswer propose(String changes) { return service.propose("job", 7, MODEL, changes).orElseThrow(); }

    private ModelProposal accepted(String changes) {
        var answer = propose(changes);
        assertEquals(List.of(), answer.problems());
        return answer.proposal();
    }

    private List<String> rejected(String changes) {
        var answer = propose(changes);
        assertNull(answer.proposal());
        return answer.problems();
    }

    private static String additions(int count) {
        return IntStream.range(0, count).mapToObj(index -> change("ADD", "model-parameter", "P" + index, "{}")).collect(Collectors.joining(",", "[", "]"));
    }

    private static String change(String op, String node, String name, String cells) {
        return "{\"op\":\"" + op + "\",\"node\":\"" + node + "\",\"name\":\"" + name + "\",\"workflowName\":null,\"type\":null,\"like\":null,\"cells\":" + cells + "}";
    }

    private static UiModel version(String version, UiProtocolType type, UiModelStatus status, String parent, String owner) {
        return new UiModel(KEY, 1, MODEL, parent, version, type, status, null, "DEMO", TIME, TIME, null, owner);
    }

    private static UiModelParam parameter(long key, String name, String value, String description) {
        return new UiModelParam(key, KEY, name, value, description, TIME);
    }

    private static UiModelMessageFlow flow(long key, String workflow, String message) {
        return new UiModelMessageFlow(key, KEY, workflow, message, null, null, null, null, null, TIME);
    }

    private static UiEqp equipment(String id) {
        return new UiEqp(1L, id, 1, UiProtocolType.SOCKET, null, true, 1, "127.0.0.1", 5000, 5, null, null, null, true, TIME, TIME, null, null);
    }
}
