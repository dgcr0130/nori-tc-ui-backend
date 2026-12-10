package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.service.EqpManagementService;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiDocumentScope;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.service.ModelFlowQueryService;
import com.nori.tc.ui.adapters.web.simulator.LiveMapSimulatorRunFacade;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** TC의 DB·Redis 읽기 도구를 공통 처리기 등록 형식으로 연결합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiToolConfiguration {
    private final TcAiReadService reads;
    private final TcAiApprovalPort publicApprovals;

    public TcAiToolConfiguration(final TcAiReadService reads, final TcAiApprovalPort publicApprovals) {
        this.reads = reads;
        this.publicApprovals = publicApprovals;
    }

    @Bean
    public AiToolRegistration tcAiOperationalSnapshot() {
        return registered(TcAiPublicTool.OPERATIONAL, this::snapshot);
    }

    @Bean
    public AiToolRegistration tcAiConnectionState() {
        return registered(TcAiPublicTool.CONNECTION, this::connection);
    }

    @Bean
    public AiToolRegistration tcAiModelRead() {
        return registered(TcAiPublicTool.MODEL, this::models);
    }

    @Bean
    public AiToolRegistration tcAiOwnPermissions(final UserPort users, final PermissionPort permissions,
            final ObjectProvider<com.nori.tc.ui.core.port.db.UiApiPermissionPort> catalog) {
        return registered(TcAiPublicTool.SELF, call -> TcAiContextTools.permissions(call, users, permissions, catalog.getIfAvailable()));
    }

    @Bean
    public AiToolRegistration tcAiModelFlows(final EqpQueryPort equipment, final ModelFlowQueryService flows,
            final TcAiApprovalPort approvals) {
        return AiToolRegistration.of(TcAiPublicTool.FLOWS.id(), contract(TcAiPublicTool.FLOWS),
                call -> TcAiContextTools.flows(call, equipment, flows, approvals));
    }

    @Bean
    public AiToolRegistration tcAiDemoScenarios(final ObjectProvider<LiveMapSimulatorRunFacade> simulator,
            final UserPort users, final PermissionPort permissions) {
        return registered(TcAiPublicTool.DEMO, call -> TcAiContextTools.demo(call, simulator.getIfAvailable(), users, permissions));
    }

    @Bean
    public AiDocumentScopeRegistration tcAiUserDocuments() {
        return document(TcAiDocumentScope.USER);
    }

    @Bean
    public AiDocumentScopeRegistration tcAiAdminDocuments() {
        return document(TcAiDocumentScope.ADMIN);
    }

    @Bean
    public AiToolRegistration tcAiDlqList() {
        return registered(TcAiPublicTool.DLQ, this::dlq);
    }

    @Bean
    public AiToolRegistration tcAiCommLogsSearch() {
        return registered(TcAiPublicTool.COMM_LOG, this::commLogs);
    }

    @Bean
    public AiToolRegistration tcAiEqpRegistration(final EqpManagementService management) {
        return registered(TcAiPublicTool.REGISTRATION, call -> registration(call, management));
    }

    private static AiToolContract contract(TcAiPublicTool tool) {
        return new AiToolContract(tool.input(), tool.output(), tool.permissions());
    }

    private static AiDocumentScopeRegistration document(TcAiDocumentScope scope) {
        return new AiDocumentScopeRegistration(scope.id(), new AiToolContract(scope.input(), scope.output(), scope.permissions()));
    }

    private AiToolRegistration registered(TcAiPublicTool tool, Function<AiToolCall, AiToolResult> read) {
        return AiToolRegistration.of(tool.id(), contract(tool), call -> {
            String resource = tool.resource(call.subject(), call.arguments());
            if (resource == null) return invalidInput();
            var denied = result(AiToolResult.Status.DENIED, List.of(), List.of());
            if (!publicApprovals.readPublic(call.subject(), call.permissionCodes(), tool, resource, call.deadline(),
                    grant -> true, false)) return denied;
            // 기존 Redis/업무 읽기를 수행하는 동안 권한 정책 잠금을 쥐지 않습니다.
            var original = read.apply(call);
            return publicApprovals.readPublic(call.subject(), call.permissionCodes(), tool, resource, call.deadline(),
                    grant -> project(original, grant, tool), denied);
        });
    }

    private static AiToolResult project(AiToolResult original, TcAiApprovalPort.PublicAccess grant, TcAiPublicTool tool) {
        var items = new ArrayList<AiToolItem>();
        boolean omitted = false;
        var fields = grant.visibleFields();
        for (AiToolItem item : original.items()) {
            if (tool == TcAiPublicTool.MODEL && !TcAiApprovalPort.modelRow(grant.modelVersionKey(), item.ref())) {
                omitted = true;
                continue;
            }
            Map<String, Object> values = new LinkedHashMap<>();
            // 브로커용 본문은 승인받은 자료에서 새로 만들고 레거시 원문을 사용하지 않습니다.
            for (String field : tool.fields()) {
                Object value = field.equals("entry.occurredAt") && item.time() != null ? item.time().toString()
                        : publicValue(item.values(), field);
                if (value == null) continue;
                if (!fields.contains(field)) { omitted = true; continue; }
                if (tool == TcAiPublicTool.SELF && field.equals("permissionCodes")) {
                    value = grant.currentPermissions().stream().sorted().toList();
                }
                String[] path = field.split("\\.", 2);
                if (path.length == 1) values.put(path[0], value);
                else {
                    @SuppressWarnings("unchecked")
                    var parent = (Map<String, Object>) values.computeIfAbsent(path[0], key -> new LinkedHashMap<>());
                    parent.put(path[1], value);
                }
            }
            boolean timeAllowed = fields.contains("occurredAt") && values.containsKey("occurredAt")
                    || fields.contains("entry.occurredAt") && values.get("entry") instanceof Map<?, ?> nested
                       && nested.containsKey("occurredAt");
            if (!values.isEmpty()) items.add(new AiToolItem(item.ref(), "승인된 업무 자료", values,
                    timeAllowed ? item.time() : null));
        }
        if (items.isEmpty() && (omitted || !original.items().isEmpty())) {
            return result(AiToolResult.Status.DENIED, List.of(), List.of());
        }
        var status = omitted && !items.isEmpty() ? AiToolResult.Status.PARTIAL : original.status();
        var missing = status == AiToolResult.Status.PARTIAL ? List.of("publicProjection") : List.<String>of();
        return new AiToolResult(status, items, missing, original.warnings(), original.retentionMeta());
    }

    private static Object publicValue(Map<String, Object> values, String field) {
        String[] parts = field.split("\\.", 2);
        Object value = values.get(parts[0]);
        if (parts.length == 2) value = value instanceof Map<?, ?> nested ? nested.get(parts[1]) : null;
        if (field.equals("activeWorks") && value instanceof List<?> rows) {
            return rows.stream().filter(Map.class::isInstance).map(Map.class::cast)
                    .map(row -> row.get("workId")).filter(String.class::isInstance)
                    .map(String.class::cast).filter(TcAiToolConfiguration::safePublicString).toList();
        }
        if (value instanceof String text && !safePublicString(text)) return null;
        return value;
    }

    private static boolean safePublicString(String text) {
        return text.length() <= 256 && !text.matches(
                "(?is).*(?:bearer\\s|[=\\p{Cc}]|SENTINEL[_:-]|[^\\s]@[^\\s]"
                + "|(?:api[_-]?key|password|passwd|secret|token|이름|성명|display[_ -]?name)\\s*:|(?:\\+82[- .]?)?0?1[016789][- .]?\\d{3,4}[- .]?\\d{4}).*");
    }

    private AiToolResult registration(final AiToolCall call, final EqpManagementService management) {
        if (!validEqp(call) || call.arguments().get("eqp") == null) return invalidInput();
        String eqp = (String) call.arguments().get("eqp");
        var detail = management.getManageDetail(eqp);
        var items = detail.map(snapshot -> TcAiToolValues.registration(eqp, snapshot,
                TcAiToolValues.conditions(call.arguments()), reads.readRegistrationLine(snapshot.eqp()))).orElseGet(List::of);
        return result(detail.isPresent() ? AiToolResult.Status.SUCCESS : AiToolResult.Status.EMPTY, items, List.of());
    }

    private AiToolResult dlq(final AiToolCall call) {
        final RedisInput input;
        try { input = redisInput(call); }
        catch (IllegalArgumentException invalid) { return invalidInput(); }
        var facts = reads.readDlq(input.eqp(), input.from(), input.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        var items = facts.items().stream().filter(fact -> fact.publicRef() != null)
                .map(fact -> TcAiToolValues.timedItem(fact.publicRef(), TcAiToolValues.DLQ_TITLE, conditions, TcAiToolValues.dlq(fact), fact.time())).toList();
        return beforeDeadline(call, result(AiToolResult.Status.valueOf(facts.status().name()),
                items, facts.missingFields()));
    }

    private AiToolResult commLogs(final AiToolCall call) {
        final RedisInput input;
        try { input = redisInput(call); }
        catch (IllegalArgumentException invalid) { return invalidInput(); }
        if (input.eqp() == null || input.from() == null) return invalidInput();
        var facts = reads.readCommLogs(input.eqp(), input.from(), input.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        var items = facts.items().stream().filter(fact -> fact.publicRef() != null)
                .map(fact -> TcAiToolValues.timedItem(fact.publicRef(), TcAiToolValues.COMM_LOG_TITLE, conditions, TcAiToolValues.commLog(fact), fact.time())).toList();
        var status = AiToolResult.Status.valueOf(facts.status().name());
        var result = status == AiToolResult.Status.PARTIAL
                ? new AiToolResult(status, items, facts.missingFields(),
                        List.of(AiToolResult.Warning.RETENTION_UNVERIFIED),
                        new AiToolResult.RetentionMeta(List.of(),
                                List.of(new AiToolResult.TimeRange(input.from(), input.to()))))
                : result(status, items, facts.missingFields());
        return beforeDeadline(call, result);
    }

    private static AiToolResult beforeDeadline(AiToolCall call, AiToolResult result) {
        if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(call.deadline())) {
            return result(AiToolResult.Status.TIMEOUT, List.of(), List.of());
        }
        return result;
    }

    private static RedisInput redisInput(AiToolCall call) {
        if (!Set.of("eqp", "from", "to").containsAll(call.arguments().keySet())) {
            throw new IllegalArgumentException("알 수 없는 입력");
        }
        Object eqp = call.arguments().get("eqp");
        if (!validEqpValue(eqp)) throw new IllegalArgumentException("설비 입력 오류");
        Instant from = utc(call.arguments().get("from"));
        Instant to = utc(call.arguments().get("to"));
        if ((from == null) != (to == null) || from != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("기간 입력 오류");
        }
        return new RedisInput((String) eqp, from, to);
    }

    private static Instant utc(Object value) {
        if (value == null) return null;
        if (!(value instanceof String text)
                || !text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z")) {
            throw new IllegalArgumentException("UTC 시각 입력 오류");
        }
        try { return Instant.parse(text); }
        catch (DateTimeParseException invalid) { throw new IllegalArgumentException("UTC 시각 입력 오류", invalid); }
    }

    private record RedisInput(String eqp, Instant from, Instant to) {}

    private AiToolResult snapshot(final AiToolCall call) {
        if (!validEqp(call) || call.arguments().get("eqp") == null) return invalidInput();
        String eqp = (String) call.arguments().get("eqp");
        var result = reads.readOperationalSnapshot(eqp);
        var items = result.snapshot() == null ? List.<AiToolItem>of()
                : List.of(TcAiToolValues.item(eqp, TcAiToolValues.SNAPSHOT_TITLE,
                        TcAiToolValues.conditions(call.arguments()), TcAiToolValues.snapshot(result.snapshot())));
        return result(AiToolResult.Status.valueOf(result.status().name()), items, result.missingFields());
    }

    private AiToolResult connection(final AiToolCall call) {
        if (!validEqp(call) || call.arguments().get("eqp") == null) return invalidInput();
        if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(call.deadline())) {
            return result(AiToolResult.Status.TIMEOUT, List.of(), List.of());
        }
        String eqp = (String) call.arguments().get("eqp");
        var connection = reads.readConnectionState(eqp);
        var items = connection.runtimeState() == null ? List.<AiToolItem>of()
                : List.of(TcAiToolValues.item(eqp, TcAiToolValues.CONNECTION_TITLE,
                        TcAiToolValues.conditions(call.arguments()), TcAiToolValues.connection(eqp, connection)));
        return beforeDeadline(call, result(AiToolResult.Status.valueOf(connection.status().name()), items,
                connection.missingFields()));
    }

    private AiToolResult models(final AiToolCall call) {
        if (!validEqp(call)) return invalidInput();
        var facts = reads.readModels((String) call.arguments().get("eqp"));
        var conditions = TcAiToolValues.conditions(call.arguments());
        List<AiToolItem> items = new ArrayList<>();
        for (var fact : facts) {
            var model = fact.model();
            String ref = Long.toString(model.modelVersionKey());
            items.add(TcAiToolValues.item(ref, TcAiToolValues.MODEL_TITLE, conditions, TcAiToolValues.model(model)));
            fact.parameters().forEach(row -> items.add(TcAiToolValues.detail(ref, "model-parameter",
                    row.modelParamKey(), TcAiToolValues.parameter(row), conditions)));
            fact.secsMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "secs-message",
                    row.secsMsgKey(), TcAiToolValues.secs(row), conditions)));
            fact.socketMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "socket-message",
                    row.socketMsgKey(), TcAiToolValues.socket(row), conditions)));
            fact.mesMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "mes-message",
                    row.mesMsgKey(), TcAiToolValues.mes(row), conditions)));
        }
        return result(items.isEmpty() ? AiToolResult.Status.EMPTY : AiToolResult.Status.SUCCESS, items, List.of());
    }

    private static boolean validEqp(final AiToolCall call) {
        if (call.arguments().keySet().stream().anyMatch(key -> !"eqp".equals(key))) return false;
        Object value = call.arguments().get("eqp");
        return validEqpValue(value);
    }

    private static boolean validEqpValue(Object value) {
        return value == null || value instanceof String text && !text.isBlank()
                && text.codePointCount(0, text.length()) <= 64;
    }

    private static AiToolResult invalidInput() {
        return result(AiToolResult.Status.FAILED, List.of(), List.of());
    }

    private static AiToolResult result(final AiToolResult.Status status, final List<AiToolItem> items,
                                       final List<String> missing) {
        return new AiToolResult(status, items, missing, List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
    }
}
