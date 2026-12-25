package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiSecretNames;
import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.modelchange.ModelChangeContext;
import com.nori.tc.ui.core.modelchange.ModelContent;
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
import java.util.function.Predicate;
import java.util.stream.Collectors;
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
    private static final String EQUIPMENT_PERMISSION = "EQP_READ";
    private final TcAiApprovalPort approvals;
    private final TcAiToolRegistrar registrar;
    private final ModelProposalService proposals;

    public TcAiModelChangeToolConfiguration(final TcAiApprovalPort approvals, final ModelProposalService proposals) {
        this.approvals = approvals;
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

    @Bean
    public AiToolRegistration tcAiModelProposeNew() {
        return registrar.registered(TcAiPublicTool.MODEL_PROPOSE_NEW, call -> TcAiToolResults.beforeDeadline(call,
                answer(proposals.proposeNew(call.jobId(), userPk(call), argument(call, "model"), argument(call, "spec"),
                        equipmentReadable(call)))));
    }

    /** 모델 이름으로 설비를 찾을 때처럼 위임받은 권한과 지금 권한에 설비 조회가 모두 있어야 합니다. */
    private boolean equipmentReadable(final AiToolCall call) {
        return call.permissionCodes().contains(EQUIPMENT_PERMISSION)
                && approvals.readPublic(call.subject(), call.permissionCodes(), TcAiPublicTool.MODEL_PROPOSE_NEW, argument(call, "model"),
                        call.deadline(), grant -> grant.currentPermissions().contains(EQUIPMENT_PERMISSION), false);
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
        context.content().mdf().ifPresent(mdf -> {
            var file = new LinkedHashMap<String, Object>();
            file.put("name", mdf.name());
            file.put("messageCount", mdf.document() == null ? null : mdf.document().messages().size());
            file.put("problem", mdf.problem());
            items.add(TcAiToolResults.item(ref + ":mdfFile", Map.of("mdfFile", file), null));
        });
        var rows = rows(context, ref);
        int room = MAX_ITEMS - items.size();
        byFocus(rows, focus).stream().limit(room).map(Row::item).forEach(items::add);
        return rows.size() <= room ? TcAiToolResults.of(AiToolResult.Status.SUCCESS, items, List.of())
                : TcAiToolResults.of(AiToolResult.Status.PARTIAL, items, List.of("itemLimit"));
    }

    /** 다른 행이 가리킬 수 있는 이름입니다. */
    private record Named(String node, String name) {}

    /**
     * 이름으로 고르는 행입니다.
     *
     * @param names 고르는 데 쓰는 이름입니다. Flow는 메시지와 업무, 레지스터는 변수와 그룹 어느 쪽으로도 고릅니다.
     * @param points 이 행이 가리키는 행입니다.
     */
    private record Row(Named self, List<String> names, List<Named> points, AiToolItem item) {}

    private static List<Row> rows(final ModelChangeContext context, final String ref) {
        var content = context.content();
        var rows = new ArrayList<Row>();
        content.parameters().forEach(row -> rows.add(row(ref, "model-parameter", row.modelParamKey(), row.paramName(), null,
                TcAiSecretNames.contains(row.paramName()) && row.paramValue() != null ? TcAiToolValues.SECRET_VALUE : row.paramValue(),
                null, row.description(), List.of())));
        content.secsMessages().forEach(row -> rows.add(row(ref, "secs-message", row.secsMsgKey(), row.secsMsgName(), null, null,
                null, row.description(), List.of())));
        content.socketMessages().forEach(row -> rows.add(row(ref, "socket-message", row.socketMsgKey(), row.socketMsgName(), null, null,
                null, row.description(), List.of())));
        content.mesMessages().forEach(row -> rows.add(row(ref, "mes-message", row.mesMsgKey(), row.mesMsgName(), null, null,
                null, row.description(), List.of())));
        content.variables().forEach(row -> rows.add(row(ref, "variableides", row.variableKey(), row.variableId(),
                row.variableIdType().name(), null, null, row.description(), List.of())));
        content.reports().forEach(row -> rows.add(row(ref, "reportides", row.reportKey(), row.reportId(), null, row.variableId(),
                row.enabled(), row.description(), named("variableides", ModelContent.ids(row.variableId())))));
        content.events().forEach(row -> rows.add(row(ref, "eventides", row.eventKey(), row.eventId(), null, row.reportId(),
                row.enabled(), row.description(), named("reportides", ModelContent.ids(row.reportId())))));
        content.flows().forEach(row -> {
            var dcopItems = content.flowDcopNames().getOrDefault(row.messageFlowKey(), List.of());
            var flow = new LinkedHashMap<String, Object>();
            flow.put("workflowName", row.workflowName());
            flow.put("messageName", row.messageName());
            flow.put("eventId", row.eventId());
            flow.put("transactionId", row.transactionId());
            flow.put("actionName", row.actionName());
            flow.put("workflowFilter", row.workflowFilter());
            flow.put("actionDataIndex", row.actionDataIndex());
            flow.put("dcopItems", dcopItems.stream().sorted().toList());
            var points = new ArrayList<Named>();
            for (String node : List.of("secs-message", "socket-message", "mes-message")) points.add(new Named(node, row.messageName()));
            points.add(new Named("eventides", row.eventId()));
            points.add(new Named("mdf", ModelContent.mdfTemplateName(row.actionDataIndex())));
            points.addAll(named("dcop-itemes", dcopItems));
            rows.add(row(ref, "workflow", row.messageFlowKey(), List.of(row.messageName(), row.workflowName()), "flow", flow, points));
        });
        content.dcopItems().forEach(row -> {
            var dcop = new LinkedHashMap<String, Object>();
            dcop.put("name", row.dcopItemName());
            dcop.put("eventId", row.eventId());
            dcop.put("variableId", row.variableId());
            dcop.put("collectionRule", row.collectionRule() == null ? null : row.collectionRule().name());
            dcop.put("calculationRule", row.calculationRule());
            dcop.put("orderRule", row.orderRule());
            rows.add(row(ref, "dcop-itemes", row.dcopItemKey(), List.of(row.dcopItemName()), "dcop", dcop,
                    List.of(new Named("eventides", row.eventId()), new Named("variableides", row.variableId()))));
        });
        content.mdf().map(ModelContent.Mdf::document).ifPresent(document -> {
            for (int index = 0; index < document.messages().size(); index++) {
                var message = document.messages().get(index);
                var mdf = new LinkedHashMap<String, Object>();
                mdf.put("name", message.name());
                mdf.put("target", message.target());
                mdf.put("output", message.output());
                mdf.put("template", message.template());
                mdf.put("fields", message.fieldsJson());
                rows.add(row(ref, "mdf", index + 1, List.of(message.name()), "mdf", mdf, List.of()));
            }
        });
        content.plcGroups().forEach(row -> {
            var group = new LinkedHashMap<String, Object>();
            group.put("name", row.messageName());
            group.put("area", row.area());
            group.put("startAddress", row.startAddress());
            group.put("readCount", row.readCount());
            group.put("pollPeriodMs", row.pollPeriodMs());
            group.put("addressQualifier", row.addressQualifier());
            group.put("description", row.description());
            rows.add(row(ref, "plc-group", row.groupKey(), List.of(row.messageName()), "plcGroup", group, List.of()));
        });
        content.plcRegisters().forEach(row -> {
            var register = new LinkedHashMap<String, Object>();
            register.put("groupName", row.groupMessageName());
            register.put("name", row.variableName());
            register.put("wordOffset", row.wordOffset());
            register.put("dataType", row.dataType());
            register.put("length", row.length());
            register.put("bitIndex", row.bitIndex());
            register.put("byteIndex", row.byteIndex());
            register.put("byteOrder", row.byteOrder());
            register.put("wordOrder", row.wordOrder());
            register.put("scale", row.scale() == null ? null : row.scale().toString());
            register.put("bcdSigned", row.bcdSigned());
            register.put("charEncoding", row.charEncoding());
            register.put("description", row.description());
            rows.add(row(ref, "plc-register", row.registerKey(), List.of(row.variableName(), row.groupMessageName()), "plcRegister", register,
                    named("plc-group", List.of(row.groupMessageName()))));
        });
        return rows;
    }

    private static Row row(final String ref, final String node, final long key, final String name, final String type,
                           final String value, final Boolean enabled, final String description, final List<Named> points) {
        var row = new LinkedHashMap<String, Object>();
        row.put("node", node);
        row.put("name", name);
        row.put("type", type);
        row.put("value", value);
        row.put("enabled", enabled);
        row.put("description", description);
        return row(ref, node, key, List.of(name), "row", row, points);
    }

    private static Row row(final String ref, final String node, final long key, final List<String> names, final String group,
                           final Map<String, Object> values, final List<Named> points) {
        return new Row(new Named(node, names.getFirst()), names, points,
                TcAiToolResults.item(ref + ":" + node + ":" + key, Map.of(group, values), null));
    }

    private static List<Named> named(final String node, final List<String> names) {
        return names.stream().map(name -> new Named(node, name)).toList();
    }

    /** 물은 이름과 같은 행, 그 행이 가리키는 행, 앞부분이 같은 행, 나머지 순서이며 그 안에서는 이름순입니다. */
    private static List<Row> byFocus(final List<Row> rows, final String focus) {
        var asked = Arrays.stream(focus.split(",")).map(name -> name.strip().toLowerCase(Locale.ROOT))
                .filter(name -> !name.isEmpty()).toList();
        var prefixes = asked.stream().map(name -> name.substring(0, name.indexOf('_') < 0 ? name.length() : name.indexOf('_') + 1)).toList();
        Predicate<Row> same = row -> row.names().stream().anyMatch(name -> asked.contains(name.toLowerCase(Locale.ROOT)));
        var pointed = rows.stream().filter(same).flatMap(row -> row.points().stream()).collect(Collectors.toSet());
        return rows.stream().sorted(Comparator.<Row>comparingInt(row -> same.test(row) ? 0 : pointed.contains(row.self()) ? 1
                        : row.names().stream().map(name -> name.toLowerCase(Locale.ROOT)).anyMatch(name -> prefixes.stream().anyMatch(name::startsWith)) ? 2 : 3)
                .thenComparing(row -> row.names().getFirst())).toList();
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
            // tc.model.proposeChange의 출력에는 없는 칸이라 새 모델일 때만 나갑니다.
            values.put("modelName", proposal.modelName());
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
