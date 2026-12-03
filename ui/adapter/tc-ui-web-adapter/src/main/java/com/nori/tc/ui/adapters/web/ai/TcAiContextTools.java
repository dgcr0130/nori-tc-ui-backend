package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.adapters.web.simulator.LiveMapSimulatorRunFacade;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.core.port.db.UiApiPermissionPort;
import com.nori.tc.ui.core.service.ModelFlowQueryService;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** 기존 인증 주체와 조회 서비스를 사용하며 클라이언트가 사용자·모델 버전을 선택하지 못하게 합니다. */
final class TcAiContextTools {
    private static final int MAX_ITEMS = 40;

    private TcAiContextTools() {}

    static AiToolResult permissions(AiToolCall call, UserPort users, PermissionPort permissions, UiApiPermissionPort catalog) {
        if (!call.arguments().isEmpty() || !call.targets().isEmpty()) return invalid();
        var current = current(call, users, permissions);
        if (current == null) return denied();
        var values = new LinkedHashMap<String, Object>();
        values.put("subject", call.subject());
        values.put("permissionCodes", List.copyOf(new TreeSet<>(current)));
        values.put("permissionScope", "TC 전체 활성 실효 권한; AI 위임 권한 목록과 다름");
        // 내부 위임에는 원래 쿠키가 없습니다. 새 권한 조회를 세션 재인증으로 표현하지 않습니다.
        values.put("sessionVerification", "요청 인입에서 세션 인증; 내부 조회에서는 원래 세션 유효성 재확인 불가");
        values.put("observedAt", call.observedAt().toString());
        var items=new ArrayList<AiToolItem>();items.add(item("actor:"+call.subject(),"본인 실효 권한",values));
        // 내부 조회의 세션 재확인 불가는 위 sessionVerification 값으로 전합니다. 질문과 무관하게 항상 비는 값이라 누락으로 세지 않습니다.
        var missing=new ArrayList<String>();
        var definitions=catalog==null?List.<com.nori.tc.ui.domain.useradmin.UiPermission>of():catalog.findAllActiveApiPermissions();
        for(String code:new TreeSet<>(current)) {
            var matched=definitions.stream().filter(row->row.isActive()&&code.equals(row.permCode())).toList();
            if(matched.isEmpty()){missing.add("permissionDefinition:"+code);continue;}
            for(var definition:matched) {
                if(items.size()>=MAX_ITEMS){missing.add("permissionDefinitions.itemLimit");break;}
                items.add(item("actor:"+call.subject()+":permission:"+definition.permId(),"본인 권한 API 정의",
                        fields("subject",call.subject(),"permCode",code,"permName",definition.permName(),"resource",definition.resource(),
                                "httpMethod",definition.httpMethod(),"matchType",definition.matchType()==null?null:definition.matchType().name(),
                                "description",definition.description(),"permissionMeaningScope","등록된 API 권한 정의; 실제 자원·상태·추가 조건의 충족을 보장하지 않음")));
            }
        }
        return result(missing.isEmpty()?AiToolResult.Status.SUCCESS:AiToolResult.Status.PARTIAL,items,missing);
    }

    static AiToolResult flows(AiToolCall call, EqpQueryPort equipment, ModelFlowQueryService flows,
            UserPort users, PermissionPort permissions) {
        String eqp = equipment(call);
        if (eqp == null) return invalid();
        var current = current(call, users, permissions);
        if (current == null || !current.containsAll(Set.of("EQP_READ", "MODEL_READ"))) return denied();
        var selected = equipment.findByEqpId(eqp);
        if (selected.isEmpty()) return result(AiToolResult.Status.EMPTY, List.of(), List.of());
        long version = selected.get().modelVersionKey();
        if (version <= 0) return result(AiToolResult.Status.PARTIAL, List.of(), List.of("modelVersionKey"));
        var summaries = flows.findFlowSummaries(version);
        var items = new ArrayList<AiToolItem>();
        var missing = new ArrayList<String>();
        for (var summary : summaries) {
            if (items.size() >= MAX_ITEMS) { missing.add("flows.itemLimit"); break; }
            var flow = flows.findFlowDetail(version, summary.flowId());
            // 요약과 상세의 불일치를 다른 버전의 정보로 채우지 않습니다.
            if (flow.flowId() != summary.flowId()) throw new IllegalStateException("Flow 식별자가 일치하지 않습니다.");
            var values = new LinkedHashMap<String, Object>();
            values.put("eqpId", eqp);
            values.put("modelVersionKey", version);
            values.put("flowId", flow.flowId());
            values.put("identity", fields("workflowName", flow.workflowName(), "messageName", flow.messageName()));
            values.put("trigger", fields("eventId", flow.eventId(), "transactionId", flow.transactionId(), "workflowFilter", flow.workflowFilter()));
            values.put("action", fields("actionName", flow.actionName(), "actionDataIndex", flow.actionDataIndex()));
            values.put("collect", flow.dcopItems().stream().map(row -> fields("dcopItemKey", row.dcopItemKey(),
                    "modelVersionKey", row.modelVersionKey(), "dcopItemName", row.dcopItemName(), "eventId", row.eventId(),
                    "variableId", row.variableId(), "collectionRule", row.collectionRule() == null ? null : row.collectionRule().name(),
                    "calculationRule", row.calculationRule(), "orderRule", row.orderRule())).toList());
            if (flow.dcopItems().stream().anyMatch(row -> row.modelVersionKey() != version)) {
                throw new IllegalStateException("Flow 수집 항목의 모델 버전이 일치하지 않습니다.");
            }
            values.put("observation", "등록 Flow 정의이며 실제 실행·배포 순서 관측은 아님");
            items.add(item(eqp + ":model:" + version + ":flow:" + flow.flowId(), "모델 Message Flow", values));
        }
        // 조회 사이 모델 연결 변경을 조용히 같은 시점의 스냅샷으로 만들지 않습니다.
        if (equipment.findByEqpId(eqp).map(row -> row.modelVersionKey() != version).orElse(true)) {
            return result(AiToolResult.Status.CONFLICT, List.of(), List.of("equipmentModelAssociationChanged"));
        }
        return result(!missing.isEmpty() ? AiToolResult.Status.PARTIAL : items.isEmpty() ? AiToolResult.Status.EMPTY : AiToolResult.Status.SUCCESS, items, missing);
    }

    static AiToolResult demo(AiToolCall call, LiveMapSimulatorRunFacade simulator,
            UserPort users, PermissionPort permissions) {
        String eqp = equipment(call);
        if (eqp == null) return invalid();
        var current = current(call, users, permissions);
        if (current == null || !current.contains("LIVE_MAP_DEMO_RUN_READ")) return denied();
        if (simulator == null) return result(AiToolResult.Status.UNSUPPORTED, List.of(), List.of("simulator"));
        var catalog = simulator.getScenarios(null);
        var runs = simulator.listRuns();
        var items = new ArrayList<AiToolItem>();
        var missing = new ArrayList<String>();
        for (var run : runs) {
            if (run.targets() == null) { missing.add("runTargets"); continue; }
            var targets = run.targets().stream().filter(target -> eqp.equals(target.eqpId())).toList();
            if (targets.isEmpty()) continue;
            if (items.size() >= MAX_ITEMS) { missing.add("runs.itemLimit"); break; }
            for (var target : targets) {
                var values = fields("eqpId", eqp, "runId", run.runId(), "mode", run.mode(), "runState", run.state(),
                        "targetState", target.state(), "scenarioId", run.scenarioId(), "createdAt", run.createdAt(),
                        "completedCycleCount", target.completedCycleCount(), "erroredCycleCount", target.erroredCycleCount());
                // RunResponse에는 실행 당시 scenario version이나 단계가 없습니다. 현재 카탈로그 revision으로 메우지 않습니다.
                values.put("scenarioVersion", null);
                values.put("scenarioSteps", null);
                values.put("observation", "해당 설비 target이 있는 실행 기록; 현재 카탈로그 버전과 실행 당시 버전의 동일성은 확인 불가");
                items.add(item(eqp + ":demo-run:" + run.runId(), "설비 데모 실행 시나리오", values));
            }
        }
        // 실행 당시 시나리오 버전·단계는 RunResponse에 없어 항상 비며, 각 실행 항목의 observation 값으로 전합니다. 누락으로 세지 않습니다.
        if (items.isEmpty()) {
            items.add(item(eqp + ":demo-association", "설비 데모 연결 조회", fields("eqpId", eqp,
                    "association", "조회한 실행 목록에 대상 설비 연결 기록 없음; 카탈로그 존재는 연결·실행 증거가 아님",
                    "catalogCount", catalog.size())));
            missing.add("equipmentScenarioAssociation");
        }
        return result(missing.isEmpty() ? AiToolResult.Status.SUCCESS : AiToolResult.Status.PARTIAL, items, missing.stream().distinct().toList());
    }

    private static Set<String> current(AiToolCall call, UserPort users, PermissionPort permissions) {
        if (call.subject() == null || !call.subject().matches("[1-9][0-9]{0,18}")) return null;
        final long id;
        try { id = Long.parseLong(call.subject()); }
        catch (NumberFormatException invalid) { return null; }
        if (users.findByUserPk(id).filter(user -> user.status() == UiUserStatus.ACTIVE).isEmpty()) return null;
        return Set.copyOf(permissions.findPermissionCodesByUserPk(id));
    }

    private static String equipment(AiToolCall call) {
        if (!call.arguments().keySet().equals(Set.of("eqp")) || !(call.arguments().get("eqp") instanceof String eqp)
                || eqp.isBlank() || eqp.codePointCount(0, eqp.length()) > 64
                || call.targets().stream().anyMatch(target -> !target.type().equals("EQP") || !eqp.equals(target.ref()))) return null;
        return eqp;
    }

    private static LinkedHashMap<String, Object> fields(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
        return result;
    }

    private static AiToolItem item(String ref, String title, Map<String, Object> values) {
        var formatted = TcAiToolValues.item(ref, title, Map.of(), textValues(values));
        var item = new AiToolItem(ref, formatted.text(), values, formatted.time());
        if (item.text().codePointCount(0, item.text().length()) <= 4000) return item;
        var limited = new LinkedHashMap<>(values);
        limited.put("textTruncated", true);
        int end = item.text().offsetByCodePoints(0, 3950);
        return new AiToolItem(ref, item.text().substring(0, end) + "\n[본문 잘림: 전체 구조 확인 불가]", limited, item.time());
    }
    private static Map<String, Object> textValues(Map<String, Object> source) {
        var formatted=new LinkedHashMap<String,Object>();
        source.forEach((key,value)->{
            if(value==null)formatted.put(key,"UNKNOWN");
            else if(value instanceof Map<?,?> map){var nested=new LinkedHashMap<String,Object>();map.forEach((k,v)->nested.put((String)k,v));formatted.put(key,textValues(nested));}
            else if((key.equals("workflowFilter")||key.equals("actionDataIndex"))&&value.equals("{}"))formatted.put(key,"빈 객체({})");
            else formatted.put(key,value);
        });
        return formatted;
    }
    private static AiToolResult invalid() { return result(AiToolResult.Status.FAILED, List.of(), List.of()); }
    private static AiToolResult denied() { return result(AiToolResult.Status.DENIED, List.of(), List.of()); }
    private static AiToolResult result(AiToolResult.Status status, List<AiToolItem> items, List<String> missing) {
        if (items.stream().anyMatch(item -> Boolean.TRUE.equals(item.values().get("textTruncated")))) {
            var actual = new ArrayList<>(missing);
            actual.add("textTruncated");
            return new AiToolResult(AiToolResult.Status.PARTIAL, items, actual, List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
        }
        return new AiToolResult(status, items, missing, List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
    }
}
