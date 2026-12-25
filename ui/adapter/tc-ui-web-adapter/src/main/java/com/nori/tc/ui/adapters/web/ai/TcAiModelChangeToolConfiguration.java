package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.modelchange.ModelChangeContext;
import com.nori.tc.ui.core.modelchange.ModelProposalAnswer;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 모델 변경안을 만드는 데 필요한 읽기와 제안 도구를 등록합니다. 적용은 화면에서 사용자가 누를 때만 합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiModelChangeToolConfiguration {
    /** 브로커가 받는 결과 항목 수입니다. */
    private static final int MAX_ITEMS = 100;
    private static final int MAX_FOCUS_LENGTH = 256;
    private final TcAiToolRegistrar registrar;
    private final ModelProposalService proposals;

    public TcAiModelChangeToolConfiguration(final TcAiApprovalPort approvals, final ModelProposalService proposals) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.proposals = proposals;
    }

    @Bean
    public AiToolRegistration tcAiModelChangeContext() {
        return registrar.registered(TcAiPublicTool.MODEL_CHANGE_CONTEXT, call -> {
            String focus = argument(call, "focus");
            if (focus.codePointCount(0, focus.length()) > MAX_FOCUS_LENGTH) return TcAiToolResults.invalidInput();
            return TcAiToolResults.beforeDeadline(call, proposals.read(argument(call, "model"), userPk(call))
                    .map(context -> context(context, focus)).orElseGet(TcAiModelChangeToolConfiguration::empty));
        });
    }

    @Bean
    public AiToolRegistration tcAiModelProposeChange() {
        return registrar.registered(TcAiPublicTool.MODEL_PROPOSE_CHANGE, call -> TcAiToolResults.beforeDeadline(call,
                proposals.propose(call.jobId(), userPk(call), argument(call, "model"), argument(call, "changes"))
                        .map(TcAiModelChangeToolConfiguration::answer).orElseGet(TcAiModelChangeToolConfiguration::empty)));
    }

    private static AiToolResult empty() {
        return TcAiToolResults.of(AiToolResult.Status.EMPTY, List.of(), List.of());
    }

    private static AiToolResult context(final ModelChangeContext context, final String focus) {
        var version = context.version();
        String ref = "model:" + version.modelVersionKey();
        var items = new ArrayList<AiToolItem>();
        var model = new LinkedHashMap<String, Object>();
        model.put("name", version.modelName());
        model.put("parent", version.parentModel());
        model.put("version", version.modelVersion());
        model.put("status", version.status().name());
        model.put("commInterface", version.commInterface().name());
        model.put("matchedBy", context.matchedBy().name());
        model.put("editState", context.editState().name());
        model.put("editOwner", context.editOwner());
        model.put("equipmentCount", context.equipmentCount());
        items.add(TcAiToolResults.item(ref, Map.of("model", model), null));
        for (String node : context.nodes()) {
            items.add(TcAiToolResults.item(ref + ":count:" + node,
                    Map.of("count", Map.of("node", node, "rows", context.content().count(node))), null));
        }
        var rows = rows(context, ref);
        int room = MAX_ITEMS - items.size();
        rows.stream().sorted(byFocus(focus)).limit(room).map(Row::item).forEach(items::add);
        return rows.size() <= room ? TcAiToolResults.of(AiToolResult.Status.SUCCESS, items, List.of())
                : TcAiToolResults.of(AiToolResult.Status.PARTIAL, items, List.of("itemLimit"));
    }

    /** 이름으로 고르는 표의 행이나 Flow입니다. Flow는 메시지와 업무 이름 어느 쪽으로도 고릅니다. */
    private record Row(List<String> names, AiToolItem item) {}

    private static List<Row> rows(final ModelChangeContext context, final String ref) {
        var content = context.content();
        var rows = new ArrayList<Row>();
        content.parameters().forEach(row -> rows.add(row(ref, "model-parameter", row.modelParamKey(), row.paramName(), null,
                TcAiToolValues.secretParameter(row.paramName()) && row.paramValue() != null ? TcAiToolValues.SECRET_VALUE : row.paramValue(),
                null, row.description())));
        content.secsMessages().forEach(row -> rows.add(row(ref, "secs-message", row.secsMsgKey(), row.secsMsgName(), null, null,
                null, row.description())));
        content.socketMessages().forEach(row -> rows.add(row(ref, "socket-message", row.socketMsgKey(), row.socketMsgName(), null, null,
                null, row.description())));
        content.mesMessages().forEach(row -> rows.add(row(ref, "mes-message", row.mesMsgKey(), row.mesMsgName(), null, null,
                null, row.description())));
        content.variables().forEach(row -> rows.add(row(ref, "variableides", row.variableKey(), row.variableId(),
                row.variableIdType().name(), null, null, row.description())));
        content.reports().forEach(row -> rows.add(row(ref, "reportides", row.reportKey(), row.reportId(), null, row.variableId(),
                row.enabled(), row.description())));
        content.events().forEach(row -> rows.add(row(ref, "eventides", row.eventKey(), row.eventId(), null, row.reportId(),
                row.enabled(), row.description())));
        content.flows().forEach(row -> {
            var flow = new LinkedHashMap<String, Object>();
            flow.put("workflowName", row.workflowName());
            flow.put("messageName", row.messageName());
            flow.put("eventId", row.eventId());
            flow.put("transactionId", row.transactionId());
            flow.put("actionName", row.actionName());
            flow.put("workflowFilter", row.workflowFilter());
            flow.put("actionDataIndex", row.actionDataIndex());
            rows.add(new Row(List.of(row.messageName(), row.workflowName()),
                    TcAiToolResults.item(ref + ":workflow:" + row.messageFlowKey(), Map.of("flow", flow), null)));
        });
        return rows;
    }

    private static Row row(final String ref, final String node, final long key, final String name, final String type,
                           final String value, final Boolean enabled, final String description) {
        var row = new LinkedHashMap<String, Object>();
        row.put("node", node);
        row.put("name", name);
        row.put("type", type);
        row.put("value", value);
        row.put("enabled", enabled);
        row.put("description", description);
        return new Row(List.of(name), TcAiToolResults.item(ref + ":" + node + ":" + key, Map.of("row", row), null));
    }

    /** 물은 이름과 같은 행, 앞부분이 같은 행, 나머지 순서이며 그 안에서는 이름순입니다. */
    private static Comparator<Row> byFocus(final String focus) {
        var asked = Arrays.stream(focus.split(",")).map(name -> name.strip().toLowerCase(Locale.ROOT))
                .filter(name -> !name.isEmpty()).toList();
        var prefixes = asked.stream().map(name -> name.substring(0, name.indexOf('_') < 0 ? name.length() : name.indexOf('_') + 1)).toList();
        return Comparator.<Row>comparingInt(row -> row.names().stream().map(name -> name.toLowerCase(Locale.ROOT))
                        .mapToInt(name -> asked.contains(name) ? 0 : prefixes.stream().anyMatch(name::startsWith) ? 1 : 2).min().orElseThrow())
                .thenComparing(row -> row.names().getFirst());
    }

    private static AiToolResult answer(final ModelProposalAnswer answer) {
        var values = new LinkedHashMap<String, Object>();
        var proposal = answer.proposal();
        if (proposal == null) {
            values.put("status", "REJECTED");
            values.put("problems", masked(answer.problems()));
        } else {
            values.put("status", "CREATED");
            values.put("proposalId", proposal.id().toString());
            values.put("expiresAt", proposal.expiresAt().toString());
            values.put("changeCount", proposal.changes().size());
            values.put("problems", List.of());
            values.put("warnings", masked(proposal.warnings()));
        }
        String ref = proposal == null ? "proposal:rejected" : "proposal:" + proposal.id();
        return TcAiToolResults.of(AiToolResult.Status.SUCCESS, List.of(TcAiToolResults.item(ref, values, null)), List.of());
    }

    /** 글에 든 이름 하나가 가림 규칙에 걸려도 이유와 경고 전체가 사라지지 않게 미리 가립니다. */
    private static List<String> masked(final List<String> texts) {
        return texts.stream().map(TcAiTextMasker::mask).toList();
    }

    private static String argument(final AiToolCall call, final String name) { return (String) call.arguments().get(name); }

    private static long userPk(final AiToolCall call) { return Long.parseLong(call.subject()); }
}
