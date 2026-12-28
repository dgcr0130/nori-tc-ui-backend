package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Boundary;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.PublicAccess;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Scope;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort.Verdict;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserAccount;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 자원 종류별 판정을 DB 없이 확인합니다. 실제 SQL은 {@link TcAiAccessApprovalPostgresTest}가 확인합니다. */
class TcAiApprovalStoreResourceTest {
    private static final Set<String> PERMISSIONS = Set.of("EQP_READ", "MODEL_READ", "COMM_LOG_READ", "DLQ_READ",
            "DEPLOY_READ", "AI_LOG_READ", "AI_TRACE_READ", "AI_CODE_READ", "LIVE_MAP_DEMO_RUN_READ", "MODEL_WRITE");
    private static final Set<String> LINES = Set.of("A_LINE");
    private final Set<String> current = new HashSet<>(PERMISSIONS);
    private final Map<String, Long> equipment = new HashMap<>(Map.of("ETC_001", 77L));
    private final Map<String, Long> models = new HashMap<>(Map.of("DEMO_MODEL", 55L));
    private final List<List<String>> blocks = new ArrayList<>();
    private final List<String> lookups = new ArrayList<>();
    private final List<Object> approvedVersions = new ArrayList<>();
    private final TcAiApprovalStore store = store();

    @ParameterizedTest
    @CsvSource({
            "PORTS, ETC_001, true", "PORTS, ETC_999, false", "PORTS, ALL, false", "LOG_EQUIPMENT, ETC_001, true", "LOG_EQUIPMENT, ALL, false",
            "OVERVIEW, ALL, true", "OVERVIEW, A_LINE, true", "OVERVIEW, NO_LINE, false", "OVERVIEW, all, false", "OVERVIEW, ETC_001, false",
            "DEPLOYS, ALL, true", "DEPLOYS, ETC_001, true", "DEPLOYS, ETC_999, false", "DEPLOYS, All, false", "DEPLOYS, A_LINE, false",
            "QUARANTINE, ALL, true", "REPAIR_TASKS, ETC_999, false",
            "LOG_ERRORS, tc-gateway, true", "LOG_ERRORS, ALL, true", "LOG_SERVICE, mes-backend, false", "TRACE_SEARCH, TC-GATEWAY, false",
            "LOG_ERRORS, all, false",
            "TRACE_READ, 4bf92f3577b34da6a3ce929d0e0e4736, true", "TRACE_READ, 4BF92F3577B34DA6, false", "TRACE_READ, 4bf92f, false",
            "CODE_SEARCH, GatewayRuntime.start, true", "CODE_SEARCH, a b, false",
            "CODE_READ, nori-tc-gateway:a/Session.java#L10-L20, true", "CODE_READ, Session.java, true", "CODE_READ, a/../b.java, false",
            "LOG_SEARCH_ERRORS, ALL, true", "LOG_SEARCH_SERVICE, mes-backend, false", "LOG_SEARCH_EQUIPMENT, ETC_001, true",
            "LOG_SEARCH_EQUIPMENT, ETC_999, false",
            "MODEL_CHANGE_CONTEXT, DEMO_MODEL, true", "MODEL_PROPOSE_CHANGE, DEMO_MODEL, true", "MODEL_CHANGE_CONTEXT, ETC_001, true",
            "MODEL_PROPOSE_CHANGE, ETC_001, true", "MODEL_PROPOSE_NEW, 아직 없는 모델, true", "MODEL_PROPOSE_NEW, DEMO_MODEL, true", "MODEL_CHANGE_CONTEXT, ETC_999, false", "MODEL_CHANGE_CONTEXT, demo_model, false",
            "MODEL, DEMO_MODEL, true", "FLOWS, DEMO_MODEL, true", "FLOWS, ETC_001, true", "FLOWS, ETC_999, false", "MODEL, demo_model, false",
            "MODEL, ' DEMO_MODEL', false", "FLOWS, 'DEMO_MODEL ', false", "PORTS, DEMO_MODEL, false", "LOG_EQUIPMENT, DEMO_MODEL, false",
            "MODEL, ETC_001, true", "MODEL, ETC_999, false", "SELF, actor:7, true", "SELF, actor:8, false"})
    void sendApprovalAndPublicReadAgreeForEveryResourceKind(TcAiPublicTool tool, String resource, boolean allowed) {
        var scope = scope(tool, resource, null);
        assertEquals(List.of(allowed ? Verdict.ALLOW : Verdict.DENY), store.checkCurrent(boundary("RESULT_READ", scope)).verdicts());
        assertEquals(List.of(allowed ? Verdict.ALLOW : Verdict.DENY), store.approveSend(boundary("QUERY_SEND", scope)).verdicts());
        assertEquals(allowed, read(tool, resource) != null);
    }

    @Test
    void wholeScopeAndFormatOnlyResourcesAreDecidedWithoutLookup() {
        for (var tool : List.of(TcAiPublicTool.OVERVIEW, TcAiPublicTool.DEPLOYS, TcAiPublicTool.LOG_ERRORS)) assertNotNull(read(tool, "ALL"));
        assertNotNull(read(TcAiPublicTool.TRACE_READ, "0123456789abcdef"));
        assertNotNull(read(TcAiPublicTool.CODE_SEARCH, "GatewayRuntime"));
        assertNotNull(read(TcAiPublicTool.CODE_READ, "GatewayRuntime.java#L1"));
        assertNotNull(read(TcAiPublicTool.MODEL_PROPOSE_NEW, "ETC_999"));
        assertEquals(List.of(), lookups);
    }

    @Test
    void onlyModelBoundToolsPinTheModelVersion() {
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.MODEL, "ETC_001", null)));
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.FLOWS, "ETC_001", null)));
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.OVERVIEW, "A_LINE", null)));
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.LOG_ERRORS, "tc-gateway", null)));
        var expected = new ArrayList<Object>(List.of(77L, 77L));
        expected.add(null);
        expected.add(null);
        assertEquals(expected, approvedVersions);
        assertEquals(77L, read(TcAiPublicTool.MODEL, "ETC_001").modelVersionKey());
        assertNull(read(TcAiPublicTool.PORTS, "ETC_001").modelVersionKey());
        equipment.put("ETC_001", null);
        assertNull(read(TcAiPublicTool.MODEL, "ETC_001"));
        assertEquals(List.of(Verdict.DENY), store.checkCurrent(boundary("RESULT_READ", scope(TcAiPublicTool.FLOWS, "ETC_001", null))).verdicts());
        assertNotNull(read(TcAiPublicTool.PORTS, "ETC_001"));
    }

    @Test
    void modelReadToolsTakeTheEquipmentFirstAndThenTheModelName() {
        for (var tool : List.of(TcAiPublicTool.MODEL, TcAiPublicTool.FLOWS)) {
            store.approveSend(boundary("QUERY_SEND", scope(tool, "DEMO_MODEL", null)));
            assertEquals(55L, read(tool, "DEMO_MODEL").modelVersionKey());
        }
        assertEquals(List.of(55L, 55L), approvedVersions);
        assertEquals(List.of(Verdict.ALLOW, Verdict.ALLOW, Verdict.DENY, Verdict.DENY), rows("DEMO_MODEL", "55", "55:model-parameter:1", "77", "555"));

        // 새 버전이 생기면 이전 버전의 행은 설비의 모델 버전이 바뀌었을 때처럼 거절됩니다.
        models.put("DEMO_MODEL", 56L);
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW), rows("DEMO_MODEL", "55:model-parameter:1", "56:model-parameter:1"));

        equipment.put("DEMO_MODEL", 77L);
        assertEquals(77L, read(TcAiPublicTool.MODEL, "DEMO_MODEL").modelVersionKey());
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW), rows("DEMO_MODEL", "56", "77"));
        equipment.put("DEMO_MODEL", null);
        assertNull(read(TcAiPublicTool.MODEL, "DEMO_MODEL"));

        equipment.remove("DEMO_MODEL");
        models.remove("DEMO_MODEL");
        assertNull(read(TcAiPublicTool.MODEL, "DEMO_MODEL"));
        assertEquals(List.of(Verdict.DENY), rows("DEMO_MODEL", "56"));
    }

    @Test
    void readingByModelNameNeedsTheSamePermissionsAndObeysFieldBlocks() {
        blocks.add(List.of(TcAiPublicTool.MODEL.id(), "row.paramValue"));
        assertFalse(read(TcAiPublicTool.MODEL, "DEMO_MODEL").visibleFields().contains("row.paramValue"));
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ",
                row("DEMO_MODEL", "55:model-parameter:1", "row.paramValue"), row("DEMO_MODEL", "55:model-parameter:1", "row.paramName"))).verdicts());
        current.remove("EQP_READ");
        assertNotNull(read(TcAiPublicTool.MODEL, "DEMO_MODEL"));
        assertNull(read(TcAiPublicTool.FLOWS, "DEMO_MODEL"));
        current.remove("MODEL_READ");
        assertNull(read(TcAiPublicTool.MODEL, "DEMO_MODEL"));
        assertEquals(List.of(Verdict.DENY), rows("DEMO_MODEL", "55"));
    }

    @Test
    void modelFoundThroughEquipmentNeedsTheEquipmentPermissionAndPinsItsVersion() {
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.MODEL_PROPOSE_CHANGE, "ETC_001", null)));
        store.approveSend(boundary("QUERY_SEND", scope(TcAiPublicTool.MODEL_PROPOSE_CHANGE, "DEMO_MODEL", null)));
        var expected = new ArrayList<Object>(List.of(77L));
        expected.add(null);
        assertEquals(expected, approvedVersions);

        var denied = new PublicAccess(Set.of("denied"), Set.of(), null);
        var withoutEquipment = Set.of("MODEL_READ", "MODEL_WRITE");
        assertSame(denied, store.readPublic("7", withoutEquipment, TcAiPublicTool.MODEL_CHANGE_CONTEXT, "ETC_001", end(), grant -> grant, denied));
        assertNotSame(denied, store.readPublic("7", withoutEquipment, TcAiPublicTool.MODEL_CHANGE_CONTEXT, "DEMO_MODEL", end(), grant -> grant, denied));

        current.remove("EQP_READ");
        assertNull(read(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "ETC_001"));
        assertNotNull(read(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "DEMO_MODEL"));
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW), store.checkCurrent(boundary("RESULT_READ",
                scope(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "ETC_001", null), scope(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "DEMO_MODEL", null))).verdicts());

        current.add("EQP_READ");
        equipment.put("ETC_001", null);
        assertNull(read(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "ETC_001"));
    }

    @Test
    void bothModelPermissionsAreNeeded() {
        current.remove("MODEL_WRITE");
        assertNull(read(TcAiPublicTool.MODEL_CHANGE_CONTEXT, "DEMO_MODEL"));
        assertNull(read(TcAiPublicTool.MODEL_PROPOSE_CHANGE, "DEMO_MODEL"));
        assertNull(read(TcAiPublicTool.MODEL_PROPOSE_NEW, "아직 없는 모델"));
        assertEquals(List.of(Verdict.DENY), store.checkCurrent(boundary("RESULT_READ",
                scope(TcAiPublicTool.MODEL_PROPOSE_CHANGE, "DEMO_MODEL", null))).verdicts());
        assertNotNull(read(TcAiPublicTool.MODEL, "ETC_001"));
    }

    @Test
    void fieldBlockAppliesToNewResourceKinds() {
        blocks.add(List.of(TcAiPublicTool.LOG_ERRORS.id(), "message"));
        assertEquals(List.of(Verdict.DENY, Verdict.ALLOW, Verdict.DENY), store.checkCurrent(boundary("RESULT_READ",
                scope(TcAiPublicTool.LOG_ERRORS, "ALL", "message"), scope(TcAiPublicTool.LOG_ERRORS, "ALL", "total.count"),
                scope(TcAiPublicTool.LOG_SERVICE, "ALL", "total.count"))).verdicts());
        assertFalse(read(TcAiPublicTool.LOG_ERRORS, "ALL").visibleFields().contains("message"));
        assertTrue(read(TcAiPublicTool.LOG_SERVICE, "ALL").visibleFields().contains("message"));
    }

    private List<Verdict> rows(String resource, String... rows) {
        return store.checkCurrent(boundary("RESULT_READ", java.util.Arrays.stream(rows).map(row -> row(resource, row, "modelName"))
                .toArray(Scope[]::new))).verdicts();
    }

    private static Scope row(String resource, String row, String field) {
        return new Scope(TcAiPublicTool.MODEL.id(), resource, row, field, "d".repeat(64), TcAiPublicTool.MODEL.permissions());
    }

    private PublicAccess read(TcAiPublicTool tool, String resource) {
        // denied에 null을 넘기면 저장소의 null 거절에 걸리므로 구별되는 값을 씁니다.
        var denied = new PublicAccess(Set.of("denied"), Set.of(), null);
        var access = store.readPublic("7", PERMISSIONS, tool, resource, end(), grant -> grant, denied);
        return access == denied ? null : access;
    }

    private TcAiApprovalStore store() {
        var users = mock(UserPort.class);
        when(users.findByUserPk(7L)).thenReturn(Optional.of(new UiUserAccount(7, "fixture", "시험", "unused", UiUserStatus.ACTIVE, null)));
        var permissions = mock(PermissionPort.class);
        when(permissions.findPermissionCodesByUserPk(7L)).thenAnswer(call -> Set.copyOf(current));
        return new TcAiApprovalStore(mock(JdbcTemplate.class, this::answer), mock(PlatformTransactionManager.class),
                users, permissions, JsonMapper.builder().build());
    }

    private Object answer(InvocationOnMock call) throws Throwable {
        if (!(call.getArguments().length > 0 && call.getArgument(0) instanceof String sql)) return RETURNS_DEFAULTS.answer(call);
        if (sql.contains("set_config")) return "";
        if (sql.contains("tc_ai_lock_policy")) return 1L;
        if (sql.contains("FROM public.tc_line WHERE line_code = ?")) {
            lookups.add(sql);
            return LINES.contains(call.<String>getArgument(2));
        }
        if (sql.contains("FROM public.tc_eqp WHERE eqp_id = ?")) {
            lookups.add(sql);
            String id = call.getArgument(2);
            if (!equipment.containsKey(id)) return List.of();
            var row = new ArrayList<Long>();
            row.add(equipment.get(id));
            return row;
        }
        if (sql.equals(JdbcModelProposalPort.CURRENT_VERSION_KEY)) {
            lookups.add(sql);
            Long version = models.get(call.<String>getArgument(2));
            return version == null ? List.of() : List.of(version);
        }
        if (sql.contains("FROM public.tc_model m JOIN public.tc_model_version v")) return models.containsKey(call.<String>getArgument(2));
        if (sql.contains("tc_user_group_member")) {
            for (String code : current) feed(call.getArgument(1), code, null);
            return null;
        }
        if (sql.contains("tc_ai_field_block")) {
            for (var block : blocks) feed(call.getArgument(2), block.get(1), block.get(0));
            return null;
        }
        if (sql.contains("INSERT INTO public.tc_ai_send_approval")) {
            Object[] arguments = call.getArguments();
            approvedVersions.add(arguments[arguments.length - 2]);
            return 1;
        }
        throw new AssertionError("예상하지 못한 SQL: " + sql);
    }

    private static void feed(RowCallbackHandler handler, String second, String first) throws Exception {
        var row = mock(ResultSet.class);
        when(row.getLong(1)).thenReturn(1L);
        when(row.getString(1)).thenReturn(first);
        when(row.getString(2)).thenReturn(second);
        handler.processRow(row);
    }

    private static Scope scope(TcAiPublicTool tool, String resource, String field) {
        return new Scope(tool.id(), resource, field == null ? null : "row", field, "d".repeat(64), tool.permissions());
    }

    private static Boundary boundary(String purpose, Scope... scopes) {
        return new Boundary("TC", "7", "job", purpose, UUID.randomUUID(), 1, end(), List.of(scopes), "d".repeat(64),
                "d".repeat(64), PERMISSIONS);
    }

    private static Instant end() { return Instant.now().plusSeconds(20); }
}
