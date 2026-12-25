package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.ModelChange.Op;
import com.nori.tc.ui.core.modelchange.ModelChangePreview.Cell;
import com.nori.tc.ui.domain.common.model.UiDcopCollectionRule;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.common.model.UiVariableIdType;
import com.nori.tc.ui.domain.model.UiModelDcopItem;
import com.nori.tc.ui.domain.model.UiModelEventId;
import com.nori.tc.ui.domain.model.UiModelMdf;
import com.nori.tc.ui.domain.model.UiModelMesMessage;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import com.nori.tc.ui.domain.model.UiModelPlcGroup;
import com.nori.tc.ui.domain.model.UiModelPlcRegister;
import com.nori.tc.ui.domain.model.UiModelReportId;
import com.nori.tc.ui.domain.model.UiModelSecsMessage;
import com.nori.tc.ui.domain.model.UiModelSocketMessage;
import com.nori.tc.ui.domain.model.UiModelVariableId;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 여러 종류의 변경을 합친 뒤의 모델로 거절과 경고를 나누는지 확인합니다. */
class ModelDraftTest {
    private static final long KEY = 11;
    private static final String MDF = """
            <mdf>
              <message name="LOAD_MES" target="MES"><template>{A}</template></message>
              <PING_EQP>PING {X}</PING_EQP>
            </mdf>
            """;
    private static final String INDEX = "{\"mdfTemplateName\":\"LOAD_MES\",\"fields\":{\"A\":\"a.b\"}}";
    private static final String FILTER = "{\"and\":[{\"from\":\"data\",\"path\":\"CEID\",\"comparison\":\"equals\",\"expected\":\"1\"}]}";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ADD    | variableides | -       | -    | 9    | {}                                    | 1번째 변경의 변수 종류(type)는 SVID, DVID, ECID, CEID 가운데 하나여야 합니다.
            ADD    | variableides | -       | svid | 9    | {}                                    | 1번째 변경의 변수 종류(type)는 SVID, DVID, ECID, CEID 가운데 하나여야 합니다.
            ADD    | variableides | -       | SVID | 1001 | {}                                    | variableides에 'SVID / 1001' 이름이 이미 있습니다.
            SET    | variableides | -       | DVID | 1001 | {"description":"x"}                   | variableides에 'DVID / 1001' 이름이 없습니다.
            ADD    | reportides   | -       | -    | R9   | {"enabled":"yes"}                     | reportides 'R9'의 enabled 값은 true, false 가운데 하나여야 합니다.
            SET    | reportides   | -       | -    | R1   | {"enabled":null}                      | reportides 'R1'의 enabled 값은 비울 수 없습니다.
            SET    | reportides   | -       | -    | R1   | {"enabled":"true"}                    | reportides 'R1' 값은 바뀌는 것이 없습니다.
            ADD    | workflow     | WORK_IN | -    | S6F11 | {"actionName":"ACT"}                 | workflow에 'WORK_IN / S6F11' 이름이 이미 있습니다.
            ADD    | workflow     | NEW     | -    | S6F11 | {}                                   | workflow 'NEW / S6F11'의 actionName 값은 비울 수 없습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"actionName":" "}                   | workflow 'WORK_IN / S6F11'의 actionName 값은 비울 수 없습니다.
            ADD    | workflow     | NEW     | -    | S9F9 | {"actionName":"ACT"}                  | workflow 'NEW / S9F9'에 적은 메시지 'S9F9'이 메시지 목록에 없습니다.
            ADD    | workflow     | NEW     | -    | S6F11 | {"actionName":"ACT","eventId":"E9"}  | workflow 'NEW / S6F11'에 적은 eventId 'E9'이 eventides에 없습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"dcopItems":"[\\"TEMP\\",\\"X\\"]"} | workflow 'WORK_IN / S6F11'에 적은 dcopItems 'X'이 dcop-itemes에 없습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"dcopItems":"[\\"TEMP\\"]"}         | workflow 'WORK_IN / S6F11' 값은 바뀌는 것이 없습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"dcopItems":"TEMP"}                 | workflow 'WORK_IN / S6F11'의 dcopItems 값은 DCOP 항목 이름의 JSON 배열이어야 합니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"dcopItems":"[1]"}                  | workflow 'WORK_IN / S6F11'의 dcopItems 값은 DCOP 항목 이름의 JSON 배열이어야 합니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"actionDataIndex":"{\\"mdfTemplateName\\":\\"X\\",\\"fields\\":{}}"} | workflow 'WORK_IN / S6F11'에 적은 mdfTemplateName 'X'이 MDF에 없습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"actionDataIndex":"{}"}             | workflow 'WORK_IN / S6F11'의 actionDataIndex 값이 올바르지 않습니다. action_data_index의 fields는 필수입니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"actionDataIndex":"{\\"mdfTemplateName\\":{},\\"fields\\":{}}"} | workflow 'WORK_IN / S6F11'의 actionDataIndex 값이 올바르지 않습니다. 글자를 적을 곳에 다른 모양의 값이 있습니다.
            SET    | workflow     | WORK_IN | -    | S6F11 | {"workflowFilter":"{\\"foo\\":1}"}   | workflow 'WORK_IN / S6F11'의 workflowFilter 값이 올바르지 않습니다. workflow_filter 루트는 and 또는 or 그룹이어야 합니다.
            ADD    | dcop-itemes  | -       | -    | NEW  | {"eventId":"E9"}                      | dcop-itemes 'NEW'에 적은 eventId 'E9'이 eventides에 없습니다.
            ADD    | dcop-itemes  | -       | -    | NEW  | {"collectionRule":"SUM"}              | dcop-itemes 'NEW'의 collectionRule 값은 FIRST, LAST, AVERAGE, MIN, MAX 가운데 하나여야 합니다.
            ADD    | dcop-itemes  | -       | -    | NEW  | {"orderRule":"1.5"}                   | dcop-itemes 'NEW'의 orderRule 값은 0부터 2147483647까지의 정수여야 합니다.
            ADD    | dcop-itemes  | -       | -    | NEW  | {"orderRule":"-1"}                    | dcop-itemes 'NEW'의 orderRule 값은 0부터 2147483647까지의 정수여야 합니다.
            ADD    | dcop-itemes  | -       | -    | NEW  | {"orderRule":"2147483648"}            | dcop-itemes 'NEW'의 orderRule 값은 0부터 2147483647까지의 정수여야 합니다.
            ADD    | mdf          | -       | -    | NEW  | {"template":"a"}                      | mdf 'NEW'의 target 값은 비울 수 없습니다.
            ADD    | mdf          | -       | -    | NEW  | {"target":"FAB"}                      | mdf 'NEW'의 target 값은 EQP, MES, WM 가운데 하나여야 합니다.
            ADD    | mdf          | -       | -    | NEW  | {"target":"EQP"}                      | mdf 'NEW' 메시지를 저장할 수 없습니다. 메시지 'NEW'는 output이 RAW_MESSAGE라 template이 필요합니다.
            ADD    | mdf          | -       | -    | NEW  | {"target":"MES","fields":"[{\\"name\\":\\"A\\"}]"} | mdf 'NEW'의 fields 값은 [{"name":글자,"var":글자,"required":참·거짓}] 모양의 JSON 배열이어야 합니다.
            ADD    | mdf          | -       | -    | LOAD_MES | {"target":"MES"}                  | mdf에 'LOAD_MES' 이름이 이미 있습니다.
            ADD    | reportides   | -       | SVID | R9   | {}                                    | 1번째 변경에 종류(type)를 쓸 수 없습니다. 종류는 variableides에만 씁니다.
            ADD    | eventides    | W       | -    | E9   | {}                                    | 1번째 변경에 workflowName을 쓸 수 없습니다. workflow와 plc-register에만 씁니다.
            """)
    void changeThatTheScreenCannotMakeIsRejected(String op, String node, String workflow, String type, String name, String cells, String problem) {
        assertEquals(List.of(problem), problems(secs(), change(op, node, empty(workflow), empty(type), name, null, cells)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            ADD    | plc-group    | -      | STATUS | {}                                                 | plc-group에 'STATUS' 이름이 이미 있습니다.
            ADD    | plc-group    | STATUS | NEW    | {}                                                 | 1번째 변경에 workflowName을 쓸 수 없습니다. workflow와 plc-register에만 씁니다.
            ADD    | plc-group    | -      | NEW    | {"area":"COIL","startAddress":"0","readCount":"1"} | plc-group 'NEW'의 pollPeriodMs 값은 비울 수 없습니다.
            SET    | plc-group    | -      | STATUS | {"startAddress":"-1"}                              | plc-group 'STATUS'의 startAddress 값은 0부터 2147483647까지의 정수여야 합니다.
            SET    | plc-group    | -      | STATUS | {"readCount":"0"}                                  | plc-group 'STATUS'의 readCount 값은 1부터 2147483647까지의 정수여야 합니다.
            SET    | plc-group    | -      | STATUS | {"pollPeriodMs":null}                              | plc-group 'STATUS'의 pollPeriodMs 값은 비울 수 없습니다.
            ADD    | plc-register | -      | V      | {}                                                 | 1번째 변경에 plc-register 소속 그룹 이름(workflowName)이 없습니다.
            ADD    | plc-register | NONE   | V      | {"wordOffset":"0","dataType":"INT16"}              | plc-register 'NONE / V'에 적은 그룹 'NONE'이 plc-group에 없습니다.
            ADD    | plc-register | STATUS | V      | {"wordOffset":"0"}                                 | plc-register 'STATUS / V'의 dataType 값은 비울 수 없습니다.
            SET    | plc-register | STATUS | SPEED  | {"bitIndex":"16"}                                  | plc-register 'STATUS / SPEED'의 bitIndex 값은 0부터 15까지의 정수여야 합니다.
            SET    | plc-register | STATUS | SPEED  | {"byteIndex":"2"}                                  | plc-register 'STATUS / SPEED'의 byteIndex 값은 0부터 1까지의 정수여야 합니다.
            SET    | plc-register | STATUS | SPEED  | {"length":"0"}                                     | plc-register 'STATUS / SPEED'의 length 값은 1부터 2147483647까지의 정수여야 합니다.
            SET    | plc-register | STATUS | SPEED  | {"scale":"NaN"}                                    | plc-register 'STATUS / SPEED'의 scale 값은 숫자여야 합니다.
            SET    | plc-register | STATUS | SPEED  | {"scale":"0.10"}                                   | plc-register 'STATUS / SPEED' 값은 바뀌는 것이 없습니다.
            SET    | plc-register | STATUS | SPEED  | {"bcdSigned":"yes"}                                | plc-register 'STATUS / SPEED'의 bcdSigned 값은 true, false 가운데 하나여야 합니다.
            SET    | plc-register | STATUS | SPEED  | {"variableName":"X"}                               | plc-register 'STATUS / SPEED'에 없는 칸입니다. 쓸 수 있는 칸: wordOffset, dataType, length, bitIndex, byteIndex, byteOrder, wordOrder, scale, bcdSigned, charEncoding, description
            """)
    void plcChangeThatTheScreenCannotMakeIsRejected(String op, String node, String group, String name, String cells, String problem) {
        assertEquals(List.of(problem), problems(plc(), change(op, node, empty(group), null, name, null, cells)));
    }

    @Test
    void groupAndRegistersAreReadTogetherAndOnlyTheirOwnGroupIsChecked() {
        var draft = draft(plc(), change("ADD", "plc-register", "NEW", null, "V", "{\"workflowName\":\"STATUS\",\"type\":null,\"name\":\"SPEED\"}", "{\"dataType\":\"int32\"}"),
                change("ADD", "plc-group", null, null, "NEW", "{\"workflowName\":null,\"type\":null,\"name\":\"STATUS\"}", "{}"));
        assertEquals(List.of(), draft.problems());
        assertEquals(List.of("새 plc-group 'NEW'은(는) 'STATUS' 그룹의 설정만 본뜹니다. 그 그룹의 레지스터는 따라오지 않습니다."), draft.warnings());
        assertEquals(List.of("NEW", "1", "V", "INT32", "", "", "", "BIG_ENDIAN", "", "0.1", "true", "", ""), ModelTable.PLC_REGISTER.values(draft.rows(ModelTable.PLC_REGISTER).getLast())
                .stream().map(value -> value == null ? "" : value).toList());
        // 레지스터를 저장하면 레지스터가 있는 그룹을 모두 다시 확인합니다. 레지스터가 없는 옛 그룹은 보지 않습니다.
        assertEquals(List.of("STATUS", "NEW"), checked(draft));
        assertEquals(List.of("EMPTY"), checked(draft(plc(), change("SET", "plc-group", null, null, "EMPTY", null, "{\"readCount\":\"3\"}"))));
        assertEquals(List.of(), checked(draft(plc(), change("ADD", "model-parameter", null, null, "A", null, "{}"))));
    }

    @Test
    void removingAGroupTakesItsRegistersWithIt() {
        var draft = draft(plc(), remove("plc-group", null, null, "STATUS"));
        assertEquals(List.of(), draft.problems());
        assertEquals(List.of("지우려는 plc-group 'STATUS'의 레지스터 2개도 함께 지워집니다: SPEED, READY."), draft.warnings());
        assertEquals(List.of(), draft.rows(ModelTable.PLC_REGISTER));
        assertEquals(List.of(), warnings(plc(), remove("plc-group", null, null, "EMPTY")));
        assertEquals(List.of("plc-register 'STATUS / NEW'에 적은 그룹 'STATUS'이 plc-group에 없습니다."), problems(plc(), remove("plc-group", null, null, "STATUS"),
                change("ADD", "plc-register", "STATUS", null, "NEW", null, "{\"wordOffset\":\"0\",\"dataType\":\"INT16\"}")));
    }

    @Test
    void newItemCollectsTheLastValueUnlessItSaysOtherwise() {
        var draft = draft(secs(), change("ADD", "dcop-itemes", null, null, "A", null, "{}"), change("ADD", "dcop-itemes", null, null, "B", null, "{\"collectionRule\":null}"),
                change("ADD", "dcop-itemes", null, null, "C", null, "{\"collectionRule\":\"MAX\"}"));
        assertEquals(Arrays.asList("LAST", null, "MAX"), draft.applied().stream().map(one -> one.after().cell("collectionRule")).toList());
        assertTrue(draft.preview().getFirst().cells().contains(new Cell("collectionRule", null, "LAST")));
        assertEquals(List.of("dcop-itemes 'B'의 collectionRule이 비어 있어 업무 서버가 이 항목을 수집하지 않습니다."), draft.warnings());
        assertEquals(List.of("dcop-itemes 'TEMP'의 collectionRule이 비어 있어 업무 서버가 이 항목을 수집하지 않습니다."),
                warnings(secs(), change("SET", "dcop-itemes", null, null, "TEMP", null, "{\"collectionRule\":\"\"}")));
        // 본뜬 행이 비어 있으면 기본값을 넣지 않습니다.
        var copied = draft(socket(), change("ADD", "dcop-itemes", null, null, "NEW", "{\"workflowName\":null,\"type\":null,\"name\":\"HIDDEN\"}", "{}"));
        assertNull(copied.applied().getFirst().after().cell("collectionRule"));
        assertEquals(1, copied.warnings().size());
        assertEquals(List.of(), warnings(socket(), change("SET", "dcop-itemes", null, null, "HIDDEN", null, "{\"orderRule\":\"1\"}")));
    }

    private static List<String> checked(ModelDraft draft) { return draft.plcGroupsToCheck().stream().map(row -> row.key().name()).toList(); }

    @Test
    void kindsAndCellsFollowTheProtocol() {
        assertEquals(List.of("이 모델의 통신 방식(SOCKET)에는 eventides 종류가 없습니다."),
                problems(socket(), change("ADD", "eventides", null, null, "E", null, "{}")));
        assertEquals(List.of("dcop-itemes 'A'에 없는 칸입니다. 쓸 수 있는 칸: variableId, collectionRule, calculationRule, orderRule"),
                problems(socket(), change("ADD", "dcop-itemes", null, null, "A", null, "{\"eventId\":\"E\"}")));
        assertEquals(List.of("workflow 'W / WO'에 없는 칸입니다. 쓸 수 있는 칸: workflowFilter, actionName, actionDataIndex, dcopItems"),
                problems(socket(), change("ADD", "workflow", "W", null, "WO", null, "{\"transactionId\":\"T\"}")));
    }

    @Test
    void lengthsUpToTheColumnSizeAreAccepted() {
        assertEquals(List.of(), problems(secs(), change("ADD", "reportides", null, null, "R".repeat(100), null, "{}")));
        assertEquals(List.of("reportides '" + "R".repeat(59) + "…' 이름이 너무 깁니다. 100자까지 쓸 수 있습니다."),
                problems(secs(), change("ADD", "reportides", null, null, "R".repeat(101), null, "{}")));
        // 공통 저장소가 다시 세는 칸은 UTF-16 단위이고, DB만 세는 칸은 글자 단위입니다.
        assertEquals(List.of(), problems(secs(), change("ADD", "dcop-itemes", null, null, "A", null, "{\"variableId\":\"" + "😀".repeat(500) + "\"}")));
        assertEquals(1, problems(secs(), change("ADD", "dcop-itemes", null, null, "A", null, "{\"variableId\":\"" + "😀".repeat(501) + "\"}")).size());
        assertEquals(List.of(), problems(secs(), change("ADD", "dcop-itemes", null, null, "A", null, "{\"calculationRule\":\"" + "😀".repeat(2000) + "\"}")));
        assertEquals(1, problems(secs(), change("ADD", "dcop-itemes", null, null, "A", null, "{\"calculationRule\":\"" + "😀".repeat(2001) + "\"}")).size());
        assertEquals(List.of(), problems(secs(), change("ADD", "workflow", "W".repeat(1000), null, "S6F11", null, "{\"actionName\":\"" + "a".repeat(200) + "\"}")));
        assertEquals(1, problems(secs(), change("ADD", "workflow", "W".repeat(1001), null, "S6F11", null, "{\"actionName\":\"a\"}")).size());
        assertEquals(1, problems(secs(), change("ADD", "workflow", "W", null, "S6F11", null, "{\"actionName\":\"" + "a".repeat(201) + "\"}")).size());
    }

    @Test
    void namesAreLookedUpInTheModelAfterEveryChange() {
        String flow = change("ADD", "workflow", "NEW", null, "S9F9", null, "{\"actionName\":\"ACT\",\"eventId\":\"E9\",\"dcopItems\":\"[\\\"D9\\\",\\\"TEMP\\\",\\\"D9\\\"]\","
                + "\"actionDataIndex\":\"{\\\"mdfTemplateName\\\":\\\"M9\\\",\\\"fields\\\":{}}\"}");
        var draft = draft(secs(), flow, change("ADD", "secs-message", null, null, "S9F9", null, "{}"), change("ADD", "eventides", null, null, "E9", null, "{}"),
                change("ADD", "dcop-itemes", null, null, "D9", null, "{\"eventId\":\"E9\"}"), change("ADD", "mdf", null, null, "M9", null, "{\"target\":\"WM\"}"));
        assertEquals(List.of(), draft.problems());
        assertEquals(List.of(), draft.warnings());
        assertEquals("[\"D9\",\"TEMP\"]", draft.applied().getFirst().after().cell("dcopItems"));
        assertEquals("true", draft.applied().get(2).after().cell("enabled"));
        assertEquals("KAFKA", draft.applied().get(4).after().cell("output"));

        // 같은 제안에서 지우는 것은 가리킬 수 없습니다.
        assertEquals(List.of("workflow 'NEW / S6F11'에 적은 메시지 'S6F11'이 메시지 목록에 없습니다."), problems(secs(),
                change("REMOVE", "secs-message", null, null, "S6F11", null, "{}"), change("ADD", "workflow", "NEW", null, "S6F11", null, "{\"actionName\":\"ACT\"}")));
        assertEquals(List.of("workflow 'NEW / MES_A'에 적은 mdfTemplateName 'LOAD_MES'이 MDF에 없습니다."), problems(secs(),
                change("REMOVE", "mdf", null, null, "LOAD_MES", null, "{}"),
                change("ADD", "workflow", "NEW", null, "MES_A", null, "{\"actionName\":\"ACT\",\"actionDataIndex\":" + JsonMapper.shared().writeValueAsString(INDEX) + "}")));
    }

    @Test
    void namesThatWereAlreadyBrokenDoNotStopAnotherChange() {
        var content = with(secs(), List.of(flow(1, "WORK_IN", "GONE", "E_GONE", "{\"mdfTemplateName\":\"GONE\",\"fields\":{}}")), MDF);
        assertEquals(List.of(), problems(content, change("SET", "workflow", "WORK_IN", null, "GONE", null, "{\"actionName\":\"NEXT\",\"eventId\":\"E_GONE\"}")));
        assertEquals(1, problems(content, change("SET", "workflow", "WORK_IN", null, "GONE", null, "{\"eventId\":\"E_GONE2\"}")).size());
        assertEquals(List.of(), problems(content, change("SET", "workflow", "WORK_IN", null, "GONE", null, "{\"eventId\":null,\"actionDataIndex\":null}")));
    }

    @Test
    void freeTextNamesOfTheScreenAreOnlyWarnedAbout() {
        assertEquals(List.of("reportides 'R9'의 variableId에 적은 이름이 variableides에 없습니다: X, Y. 이름을 확인해 주세요."),
                warnings(secs(), change("ADD", "reportides", null, null, "R9", null, "{\"variableId\":\"1001, X,Y ,X\"}")));
        assertEquals(List.of("eventides 'E9'의 reportId에 적은 이름이 reportides에 없습니다: R8. 이름을 확인해 주세요."),
                warnings(secs(), change("ADD", "eventides", null, null, "E9", null, "{\"reportId\":\"R1,R8\"}")));
        assertEquals(List.of("dcop-itemes 'D'의 variableId에 적은 이름이 variableides에 없습니다: 1001,1002. 이름을 확인해 주세요."),
                warnings(secs(), change("ADD", "dcop-itemes", null, null, "D", null, "{\"variableId\":\"1001,1002\"}")));
        assertEquals(List.of(), warnings(secs(), change("ADD", "reportides", null, null, "R9", null, "{\"variableId\":\"1001,NEW\"}"),
                change("ADD", "variableides", null, "ECID", "NEW", null, "{}")));
        // SOCKET 모델에는 변수 목록이 없습니다.
        assertEquals(List.of(), warnings(socket(), change("ADD", "dcop-itemes", null, null, "D", null, "{\"variableId\":\"ANY\"}")));
    }

    @Test
    void removedNamesThatAreStillUsedAreWarnedAbout() {
        assertEquals(List.of("지우려는 variableides 'SVID / 1001'을(를) 쓰는 곳이 있습니다: reportides R1, dcop-itemes TEMP. 함께 확인해 주세요."),
                warnings(secs(), remove("variableides", null, "SVID", "1001")));
        assertEquals(List.of("지우려는 reportides 'R1'을(를) 쓰는 곳이 있습니다: eventides E1. 함께 확인해 주세요."), warnings(secs(), remove("reportides", null, null, "R1")));
        assertEquals(List.of("지우려는 eventides 'E1'을(를) 쓰는 곳이 있습니다: workflow WORK_IN / S6F11, dcop-itemes TEMP. 함께 확인해 주세요."),
                warnings(secs(), remove("eventides", null, null, "E1")));
        assertEquals(List.of("지우려는 dcop-itemes 'TEMP'을(를) 쓰는 곳이 있습니다: workflow WORK_IN / S6F11. 그 Flow와의 연결도 함께 없어집니다."),
                warnings(secs(), remove("dcop-itemes", null, null, "TEMP")));
        assertEquals(List.of("지우려는 mdf 'LOAD_MES'을(를) 쓰는 곳이 있습니다: workflow WORK_IN / S6F11. 함께 확인해 주세요."), warnings(secs(), remove("mdf", null, null, "LOAD_MES")));
        assertEquals(List.of("지우려는 secs-message 'S6F11' 메시지를 쓰는 Flow가 있습니다. 업무 WORK_IN, WORK_OUT의 Flow를 함께 확인해 주세요."),
                warnings(secs(), remove("secs-message", null, null, "S6F11")));
        // 쓰는 쪽을 함께 지우면 끊어지는 것이 없습니다.
        assertEquals(List.of(), warnings(secs(), remove("mdf", null, null, "LOAD_MES"), remove("workflow", "WORK_IN", null, "S6F11")));
        // 종류가 다른 같은 ID가 남아 있으면 끊어지지 않습니다.
        assertEquals(List.of(), warnings(secs(), remove("variableides", null, "SVID", "1001"), change("ADD", "variableides", null, "DVID", "1001", null, "{}")));
    }

    @Test
    void likeCopiesTheVisibleCellsThatWereNotWritten() {
        var draft = draft(secs(), change("ADD", "workflow", "COPY", null, "MES_A", "{\"workflowName\":\"WORK_IN\",\"type\":null,\"name\":\"S6F11\"}", "{\"eventId\":null,\"actionName\":\"ACT2\"}"),
                change("ADD", "dcop-itemes", null, null, "TEMP2", "{\"workflowName\":null,\"type\":null,\"name\":\"TEMP\"}", "{\"orderRule\":\"07\"}"),
                change("ADD", "mdf", null, null, "PONG", "{\"workflowName\":null,\"type\":null,\"name\":\"PING_EQP\"}", "{}"),
                change("ADD", "variableides", null, "DVID", "1001", "{\"workflowName\":null,\"type\":\"SVID\",\"name\":\"1001\"}", "{}"));
        assertEquals(List.of(), draft.problems());
        assertEquals(cells("eventId", null, "transactionId", "T", "workflowFilter", FILTER, "actionName", "ACT2", "actionDataIndex", INDEX, "dcopItems", "[\"TEMP\"]"),
                draft.applied().get(0).after().cells());
        assertEquals(cells("eventId", "E1", "variableId", "1001", "collectionRule", "LAST", "calculationRule", "x*2", "orderRule", "7"), draft.applied().get(1).after().cells());
        assertNull(draft.applied().get(1).after().id());
        assertEquals(cells("target", "EQP", "output", "RAW_MESSAGE", "template", "PING {X}", "fields", null), draft.applied().get(2).after().cells());
        assertEquals(cells("description", "온도"), draft.applied().get(3).after().cells());

        // 화면에 보이지 않는 칸은 본뜨지 않습니다.
        var socket = draft(socket(), change("ADD", "dcop-itemes", null, null, "NEW", "{\"workflowName\":null,\"type\":null,\"name\":\"HIDDEN\"}", "{}"));
        assertNull(socket.applied().getFirst().after().cell("eventId"));
        assertEquals("V", socket.applied().getFirst().after().cell("variableId"));

        assertEquals(List.of("본뜰 workflow 'NONE / S6F11' 행이 없습니다."), problems(secs(),
                change("ADD", "workflow", "COPY", null, "MES_A", "{\"workflowName\":\"NONE\",\"type\":null,\"name\":\"S6F11\"}", "{}")));
        assertEquals(List.of("workflow 'COPY / MES_A'의 본뜰 행은 workflowName, type, name 칸으로 적어야 합니다."), problems(secs(),
                change("ADD", "workflow", "COPY", null, "MES_A", "{\"workflowName\":\"WORK_IN\",\"name\":\"S6F11\"}", "{}")));
        assertEquals(List.of("1번째 변경의 본뜰 행에 workflow 업무 이름(workflowName)이 없습니다."), problems(secs(),
                change("ADD", "workflow", "COPY", null, "MES_A", "{\"workflowName\":null,\"type\":null,\"name\":\"S6F11\"}", "{}")));
    }

    @Test
    void setKeepsEveryOtherCellIncludingTheHiddenOne() {
        var draft = draft(socket(), change("SET", "dcop-itemes", null, null, "HIDDEN", null, "{\"collectionRule\":\"LAST\"}"));
        assertEquals(List.of(new ModelChangePreview(Op.SET, "dcop-itemes", "HIDDEN", null, null, List.of(new Cell("collectionRule", null, "LAST")))), draft.preview());
        assertEquals(List.of("HIDDEN", "V_OLD", "V", "LAST", "", ""), ModelTable.DCOP.values(draft.rows(ModelTable.DCOP).getFirst()).stream()
                .map(value -> value == null ? "" : value).toList());
        assertEquals(9L, draft.rows(ModelTable.DCOP).getFirst().id());
    }

    @Test
    void mdfChangesNeedAReadableFile() {
        String add = change("ADD", "mdf", null, null, "NEW", null, "{\"target\":\"MES\"}");
        assertEquals(List.of("이 모델에는 MDF 파일이 없습니다. 모델 화면에서 MDF 파일을 먼저 올려 주세요."), problems(with(secs(), List.of(), null), add));
        assertEquals(List.of("지금 MDF 파일을 읽지 못해 바꿀 수 없습니다. XML 형식이 올바르지 않습니다."), problems(with(secs(), List.of(), "<mdf>"), add));
        assertEquals(List.of("MDF에는 메시지가 하나 이상 있어야 합니다. 마지막 메시지는 지울 수 없습니다."),
                problems(secs(), remove("mdf", null, null, "PING_EQP"), remove("mdf", null, null, "LOAD_MES")));
        assertEquals(List.of("MDF 파일을 읽지 못해 mdfTemplateName 'LOAD_MES'이 있는지 확인할 수 없습니다. XML 형식이 올바르지 않습니다."),
                problems(with(secs(), List.of(), "<mdf>"), change("ADD", "workflow", "W", null, "S6F11", null,
                        "{\"actionName\":\"A\",\"actionDataIndex\":" + JsonMapper.shared().writeValueAsString(INDEX) + "}")));
    }

    @Test
    void rewritingAShorthandMessageIsWarnedAbout() {
        assertEquals(List.of("mdf 'PING_EQP' 메시지는 축약 형식이라 message 태그를 쓰는 명시 형식으로 바꿔 저장합니다."),
                warnings(secs(), change("SET", "mdf", null, null, "PING_EQP", null, "{\"template\":\"PING2\"}")));
        assertEquals(List.of("mdf 'LOAD_MES' 메시지 안에 있는 주석이나 업무 서버가 쓰지 않는 내용은 저장하면 없어집니다."),
                warnings(with(secs(), List.of(), MDF.replace("<template>", "<!-- 주석 --><template>")), change("SET", "mdf", null, null, "LOAD_MES", null, "{\"template\":\"B\"}")));
    }

    @Test
    void longNamesStayInsideTheTextLimitOfTheTool() {
        String name = "긴\"\\\\".repeat(200);
        String escaped = name.replace("\"", "\\\"");
        var problems = problems(secs(), change("ADD", "workflow", escaped, null, escaped, null, "{\"actionName\":\"A\"}"));
        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().codePointCount(0, problems.getFirst().length()) <= 256, problems.getFirst());
        problems = problems(secs(), change("SET", "workflow", "WORK_IN", null, "S6F11", null, "{\"actionDataIndex\":\"{\\\"" + "k".repeat(900) + "\\\":1}\"}"));
        assertTrue(problems.getFirst().length() <= 256, problems.getFirst());
    }

    private static UiProtocolType protocol(ModelContent content) {
        return !content.plcGroups().isEmpty() ? UiProtocolType.PLC : content.socketMessages().isEmpty() ? UiProtocolType.SECS : UiProtocolType.SOCKET;
    }

    private static ModelDraft draft(ModelContent content, String... changes) {
        var protocol = protocol(content);
        var parsed = ModelChangeParser.parse("[" + String.join(",", changes) + "]", protocol);
        assertEquals(List.of(), parsed.problems());
        return ModelDraft.of(content, protocol, parsed.changes());
    }

    private static List<String> problems(ModelContent content, String... changes) {
        var protocol = protocol(content);
        var parsed = ModelChangeParser.parse("[" + String.join(",", changes) + "]", protocol);
        return parsed.problems().isEmpty() ? ModelDraft.of(content, protocol, parsed.changes()).problems() : parsed.problems();
    }

    private static List<String> warnings(ModelContent content, String... changes) {
        var draft = draft(content, changes);
        assertEquals(List.of(), draft.problems());
        return draft.warnings();
    }

    private static String empty(String value) { return "-".equals(value) ? null : value; }

    private static String remove(String node, String workflow, String type, String name) { return change("REMOVE", node, workflow, type, name, null, "{}"); }

    private static String change(String op, String node, String workflow, String type, String name, String like, String cells) {
        return "{\"op\":\"" + op + "\",\"node\":\"" + node + "\",\"name\":\"" + name + "\",\"workflowName\":" + quoted(workflow) + ",\"type\":" + quoted(type)
                + ",\"like\":" + like + ",\"cells\":" + cells + "}";
    }

    private static String quoted(String value) { return value == null ? null : "\"" + value + "\""; }

    private static Map<String, String> cells(String... namesAndValues) {
        var cells = new LinkedHashMap<String, String>();
        for (int index = 0; index < namesAndValues.length; index += 2) cells.put(namesAndValues[index], namesAndValues[index + 1]);
        return cells;
    }

    private static ModelContent secs() {
        return new ModelContent(List.of(), List.of(new UiModelSecsMessage(1, KEY, "S6F11", null, null)), List.of(), List.of(new UiModelMesMessage(1, KEY, "MES_A", null, null)),
                List.of(new UiModelVariableId(1, KEY, "1001", UiVariableIdType.SVID, "온도", null), new UiModelVariableId(2, KEY, "1002", UiVariableIdType.DVID, null, null)),
                List.of(new UiModelReportId(1, KEY, "R1", "1001,1002", true, null, null)), List.of(new UiModelEventId(1, KEY, "E1", "R1", true, null, null)),
                List.of(flow(1, "WORK_IN", "S6F11", "E1", INDEX), flow(2, "WORK_OUT", "S6F11", null, null)), Map.of(1L, List.of("TEMP")), List.of(mdf(MDF)),
                List.of(new UiModelDcopItem(5L, KEY, "TEMP", "E1", "1001", UiDcopCollectionRule.LAST, "x*2", 1, null)), List.of(), List.of());
    }

    private static ModelContent socket() {
        return new ModelContent(List.of(), List.of(), List.of(new UiModelSocketMessage(1, KEY, "WO", null, null)), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(),
                List.of(), List.of(new UiModelDcopItem(9L, KEY, "HIDDEN", "V_OLD", "V", null, null, null, null)), List.of(), List.of());
    }

    private static ModelContent plc() {
        return new ModelContent(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), Map.of(), List.of(), List.of(),
                List.of(new UiModelPlcGroup(1, KEY, "STATUS", "HOLDING_REGISTER", 100, 10, null, 1000, null, null),
                        new UiModelPlcGroup(2, KEY, "EMPTY", "COIL", 0, 9999, null, 1000, null, null)),
                List.of(new UiModelPlcRegister(1, 1, "STATUS", 1, "SPEED", "FLOAT32", null, null, null, "BIG_ENDIAN", null, 0.1, true, null, null, null),
                        new UiModelPlcRegister(2, 1, "STATUS", 0, "READY", "BOOL", null, 3, null, null, null, null, null, null, null, null)));
    }

    private static ModelContent with(ModelContent base, List<UiModelMessageFlow> flows, String mdf) {
        return new ModelContent(base.parameters(), base.secsMessages(), base.socketMessages(), base.mesMessages(), base.variables(), base.reports(), base.events(),
                flows, Map.of(), mdf == null ? List.of() : List.of(mdf(mdf)), base.dcopItems(), List.of(), List.of());
    }

    private static UiModelMdf mdf(String xml) { return new UiModelMdf(1, KEY, "MDF", xml.getBytes(StandardCharsets.UTF_8), null); }

    private static UiModelMessageFlow flow(long key, String workflow, String message, String event, String index) {
        return new UiModelMessageFlow(key, KEY, workflow, message, event, "T", FILTER, "ACT", index, null);
    }
}
