package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.ModelRow.Key;
import com.nori.tc.ui.domain.common.model.UiDcopCollectionRule;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 변경안으로 바꿀 수 있는 모델 상세 종류입니다.
 * 저장하는 순서이기도 합니다. 다른 종류가 가리키는 종류를 먼저 두고, 모두를 가리키는 Flow를 마지막에 둡니다.
 */
enum ModelTable {
    PARAMETER("model-parameter", 1000, List.of(ModelColumn.text("value", 2000), description()),
            content -> content.parameters().stream().map(row -> ModelRow.of(name(row.paramName()), null,
                    "value", row.paramValue(), "description", row.description())).toList()),
    SECS_MESSAGE("secs-message", 1000, List.of(description()), content -> content.secsMessages().stream()
            .map(row -> ModelRow.of(name(row.secsMsgName()), null, "description", row.description())).toList()),
    SOCKET_MESSAGE("socket-message", 1000, List.of(description()), content -> content.socketMessages().stream()
            .map(row -> ModelRow.of(name(row.socketMsgName()), null, "description", row.description())).toList()),
    MES_MESSAGE("mes-message", 1000, List.of(description()), content -> content.mesMessages().stream()
            .map(row -> ModelRow.of(name(row.mesMsgName()), null, "description", row.description())).toList()),
    VARIABLE("variableides", 1000, List.of(description()), content -> content.variables().stream()
            .map(row -> ModelRow.of(new Key(null, row.variableIdType().name(), row.variableId()), null,
                    "description", row.description())).toList()),
    REPORT("reportides", 100, List.of(ModelColumn.text("variableId", 1000), enabled(), description()),
            content -> content.reports().stream().map(row -> ModelRow.of(name(row.reportId()), null, "variableId", row.variableId(),
                    "enabled", Boolean.toString(row.enabled()), "description", row.description())).toList()),
    EVENT("eventides", 100, List.of(ModelColumn.text("reportId", 1000), enabled(), description()),
            content -> content.events().stream().map(row -> ModelRow.of(name(row.eventId()), null, "reportId", row.reportId(),
                    "enabled", Boolean.toString(row.enabled()), "description", row.description())).toList()),
    /** 이름, 영역과 배치의 규칙은 저장하는 쪽이 압니다({@code ModelDetailCommandPort.findPlcProblems}). */
    PLC_GROUP("plc-group", 1000, List.of(ModelColumn.code("area").notEmpty(),
            ModelColumn.integer("startAddress", 0, Integer.MAX_VALUE).notEmpty(), ModelColumn.integer("readCount", 1, Integer.MAX_VALUE).notEmpty(),
            ModelColumn.integer("pollPeriodMs", 1, Integer.MAX_VALUE).notEmpty(), ModelColumn.text("addressQualifier", 100), description()),
            content -> content.plcGroups().stream().map(row -> ModelRow.of(name(row.messageName()), null, "area", row.area(),
                    "startAddress", Integer.toString(row.startAddress()), "readCount", Integer.toString(row.readCount()),
                    "pollPeriodMs", Integer.toString(row.pollPeriodMs()), "addressQualifier", row.addressQualifier(),
                    "description", row.description())).toList()),
    PLC_REGISTER("plc-register", 1000, List.of(ModelColumn.integer("wordOffset", 0, Integer.MAX_VALUE).notEmpty(),
            ModelColumn.code("dataType").notEmpty(), ModelColumn.integer("length", 1, Integer.MAX_VALUE),
            ModelColumn.integer("bitIndex", 0, 15), ModelColumn.integer("byteIndex", 0, 1), ModelColumn.code("byteOrder"),
            ModelColumn.code("wordOrder"), ModelColumn.decimal("scale"), ModelColumn.oneOf("bcdSigned", "true", "false"),
            ModelColumn.text("charEncoding", 50), description()),
            content -> content.plcRegisters().stream().map(row -> ModelRow.of(new Key(row.groupMessageName(), null, row.variableName()), null,
                    "wordOffset", Integer.toString(row.wordOffset()), "dataType", row.dataType(), "length", text(row.length()),
                    "bitIndex", text(row.bitIndex()), "byteIndex", text(row.byteIndex()), "byteOrder", row.byteOrder(),
                    "wordOrder", row.wordOrder(), "scale", text(row.scale()), "bcdSigned", text(row.bcdSigned()),
                    "charEncoding", row.charEncoding(), "description", row.description())).toList()),
    DCOP("dcop-itemes", 1000, List.of(ModelColumn.text("eventId", 100), ModelColumn.text("variableId", 1000).countedInUtf16(),
            ModelColumn.oneOf("collectionRule", Arrays.stream(UiDcopCollectionRule.values()).map(Enum::name).toArray(String[]::new))
                    .unlessWritten(UiDcopCollectionRule.LAST.name()),
            ModelColumn.text("calculationRule", 2000), ModelColumn.integer("orderRule", 0, Integer.MAX_VALUE)),
            content -> content.dcopItems().stream().map(row -> ModelRow.of(name(row.dcopItemName()), row.dcopItemKey(),
                    "eventId", row.eventId(), "variableId", row.variableId(),
                    "collectionRule", row.collectionRule() == null ? null : row.collectionRule().name(),
                    "calculationRule", row.calculationRule(),
                    "orderRule", text(row.orderRule()))).toList()),
    MDF("mdf", 1000, List.of(ModelColumn.oneOf("target", MdfDocument.TARGETS).notEmpty(),
            ModelColumn.oneOf("output", MdfDocument.OUTPUTS), ModelColumn.text("template", Integer.MAX_VALUE),
            ModelColumn.text("fields", Integer.MAX_VALUE).checked(ModelColumn::mdfFields)),
            content -> content.mdf().map(ModelContent.Mdf::document).stream().flatMap(document -> document.messages().stream())
                    .map(message -> ModelRow.of(name(message.name()), null, "target", message.target(), "output", message.output(),
                            "template", message.template(), "fields", ModelColumn.fields(message.fields()))).toList()),
    FLOW("workflow", 1000, List.of(ModelColumn.text("eventId", 200), ModelColumn.text("transactionId", 2000).countedInUtf16(),
            ModelColumn.text("workflowFilter", 4000).countedInUtf16().checked(ModelColumn::workflowFilter),
            ModelColumn.text("actionName", 200).notEmpty(),
            ModelColumn.text("actionDataIndex", 4000).checked(ModelColumn::actionDataIndex),
            ModelColumn.text("dcopItems", Integer.MAX_VALUE).checked(ModelColumn::dcopItems)),
            content -> content.flows().stream().map(row -> ModelRow.of(new Key(row.workflowName(), null, row.messageName()),
                    row.messageFlowKey(), "eventId", row.eventId(), "transactionId", row.transactionId(),
                    "workflowFilter", row.workflowFilter(), "actionName", row.actionName(), "actionDataIndex", row.actionDataIndex(),
                    "dcopItems", ModelColumn.names(content.flowDcopNames().getOrDefault(row.messageFlowKey(), List.of())))).toList());

    /** 화면이 통신 방식마다 보여 주는 종류와 순서입니다. */
    private static final List<String> SECS_NODES = List.of("model-parameter", "secs-message", "mes-message", "variableides",
            "reportides", "eventides", "workflow", "mdf", "dcop-itemes");
    private static final List<String> SOCKET_NODES = List.of("model-parameter", "socket-message", "mes-message", "workflow",
            "mdf", "dcop-itemes");
    private static final List<String> PLC_NODES = List.of("model-parameter", "plc-group", "plc-register", "mes-message", "mdf",
            "dcop-itemes");
    /** 화면이 SOCKET 모델에서 보여 주지 않는 칸입니다. */
    private static final Set<String> HIDDEN_ON_SOCKET = Set.of("eventId", "transactionId");

    private final String node;
    private final int maxNameLength;
    private final List<ModelColumn> columns;
    private final Function<ModelContent, List<ModelRow>> rows;

    ModelTable(final String node, final int maxNameLength, final List<ModelColumn> columns,
               final Function<ModelContent, List<ModelRow>> rows) {
        this.node = node;
        this.maxNameLength = maxNameLength;
        this.columns = columns;
        this.rows = rows;
    }

    String node() { return node; }

    int maxNameLength() { return maxNameLength; }

    /** 이름을 뺀 칸 가운데 이 통신 방식에서 보고 바꿀 수 있는 칸입니다. */
    List<ModelColumn> columns(final UiProtocolType commInterface) {
        return commInterface != UiProtocolType.SOCKET ? columns
                : columns.stream().filter(column -> !HIDDEN_ON_SOCKET.contains(column.name())).toList();
    }

    /** 행의 순서는 화면과 같습니다. 읽지 못하는 MDF는 행이 없습니다. */
    List<ModelRow> rows(final ModelContent content) { return rows.apply(content); }

    /** {@code ModelDetailCommandPort.saveDetailRows}가 받는 값의 순서입니다. */
    List<String> values(final ModelRow row) {
        var values = new ArrayList<String>();
        for (var column : columns) values.add(row.cell(column.name()));
        if (this == PLC_REGISTER) {
            values.add(1, row.key().name());
            values.addFirst(row.key().workflowName());
            return values;
        }
        if (usesType()) values.addFirst(row.key().type());
        values.addFirst(row.key().name());
        return values;
    }

    /** Flow의 업무 이름이나 레지스터의 소속 그룹처럼 이름을 하나 더 쓰면 참입니다. */
    boolean usesWorkflowName() { return this == FLOW || this == PLC_REGISTER; }

    boolean usesType() { return this == VARIABLE; }

    /** 받는 설비 통신 메시지이면 참입니다. */
    boolean communicationMessage() { return this == SECS_MESSAGE || this == SOCKET_MESSAGE; }

    boolean message() { return communicationMessage() || this == MES_MESSAGE; }

    /** 없는 종류이면 null입니다. */
    static ModelTable find(final String node) {
        return Arrays.stream(values()).filter(table -> table.node.equals(node)).findFirst().orElse(null);
    }

    static List<String> nodes(final UiProtocolType commInterface) {
        return switch (commInterface) {
            case SECS -> SECS_NODES;
            case SOCKET -> SOCKET_NODES;
            case PLC -> PLC_NODES;
        };
    }

    private static Key name(final String name) { return new Key(null, null, name); }

    private static String text(final Object value) { return value == null ? null : value.toString(); }

    private static ModelColumn description() { return ModelColumn.text("description", 2000); }

    private static ModelColumn enabled() { return ModelColumn.oneOf("enabled", "true", "false").orElse("true"); }
}
