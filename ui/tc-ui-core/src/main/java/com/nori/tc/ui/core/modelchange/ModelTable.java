package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * 변경안으로 바꿀 수 있는 모델 상세 종류입니다.
 * 행의 값은 {@code ModelDetailCommandPort.saveDetailRows}가 받는 순서(이름, 나머지 칸)입니다.
 */
enum ModelTable {
    PARAMETER("model-parameter", List.of("value", "description"), content -> content.parameters().stream()
            .map(row -> row(row.paramName(), row.paramValue(), row.description())).toList()),
    SECS_MESSAGE("secs-message", List.of("description"), content -> content.secsMessages().stream()
            .map(row -> row(row.secsMsgName(), row.description())).toList()),
    SOCKET_MESSAGE("socket-message", List.of("description"), content -> content.socketMessages().stream()
            .map(row -> row(row.socketMsgName(), row.description())).toList()),
    MES_MESSAGE("mes-message", List.of("description"), content -> content.mesMessages().stream()
            .map(row -> row(row.mesMsgName(), row.description())).toList());

    /** 화면이 통신 방식마다 보여 주는 종류와 순서입니다. */
    private static final List<String> SECS_NODES = List.of("model-parameter", "secs-message", "mes-message", "variableides",
            "reportides", "eventides", "workflow", "mdf", "dcop-itemes");
    private static final List<String> SOCKET_NODES = List.of("model-parameter", "socket-message", "mes-message", "workflow",
            "mdf", "dcop-itemes");
    private static final List<String> PLC_NODES = List.of("model-parameter", "plc-group", "plc-register", "mes-message", "mdf",
            "dcop-itemes");

    private final String node;
    private final List<String> columns;
    private final Function<ModelContent, List<List<String>>> rows;

    ModelTable(final String node, final List<String> columns, final Function<ModelContent, List<List<String>>> rows) {
        this.node = node;
        this.columns = columns;
        this.rows = rows;
    }

    String node() { return node; }

    /** 이름을 뺀 칸입니다. */
    List<String> columns() { return columns; }

    List<List<String>> rows(final ModelContent content) { return rows.apply(content); }

    /** 받는 설비 통신 메시지이면 참입니다. */
    boolean communicationMessage() { return this == SECS_MESSAGE || this == SOCKET_MESSAGE; }

    boolean message() { return communicationMessage() || this == MES_MESSAGE; }

    /** 바꿀 수 없는 종류이면 null입니다. */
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

    /** 값이 없는 칸은 null로 둡니다. */
    private static List<String> row(final String... cells) {
        return new ArrayList<>(Arrays.asList(cells));
    }
}
