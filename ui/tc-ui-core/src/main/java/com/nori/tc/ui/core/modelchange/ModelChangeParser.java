package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.ModelRow.Key;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.common.model.UiVariableIdType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 변경안 JSON을 읽습니다. 형식이 틀리면 변경 대신 사용자가 읽을 이유를 담습니다. */
final class ModelChangeParser {
    static final int MAX_CHANGES = 8;
    private static final Set<String> FIELDS = Set.of("op", "node", "name", "workflowName", "type", "like", "cells");
    private static final Set<String> LIKE_FIELDS = Set.of("workflowName", "type", "name");
    private static final List<String> VARIABLE_TYPES = Arrays.stream(UiVariableIdType.values()).map(Enum::name).toList();
    static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    // DB가 저장하지 못하는 글자(NUL, 짝이 맞지 않는 surrogate)와 표의 한 칸에 넣을 수 없는 제어 문자입니다.
    static final Pattern FORBIDDEN_IN_NAME = Pattern.compile("\\p{Cc}|\\p{Cs}");
    private static final Pattern FORBIDDEN_IN_VALUE = Pattern.compile("[\\p{Cc}&&[^\\n\\r\\t]]|\\p{Cs}");

    record Parsed(List<ModelChange> changes, List<String> problems) {}

    private final UiProtocolType commInterface;
    private final List<ModelChange> changes = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();

    private ModelChangeParser(final UiProtocolType commInterface) { this.commInterface = commInterface; }

    static Parsed parse(final String text, final UiProtocolType commInterface) {
        JsonNode root;
        try {
            root = JSON.readTree(text);
        } catch (JacksonException invalid) {
            return new Parsed(List.of(), List.of("변경 내용의 형식이 올바르지 않습니다."));
        }
        return root.isArray() && !root.isEmpty() ? parse(root, commInterface)
                : new Parsed(List.of(), List.of("바꿀 내용이 없습니다. 한 번에 1개부터 " + MAX_CHANGES + "개까지 바꿀 수 있습니다."));
    }

    /** @param changes 비어 있을 수 있는 JSON 배열 */
    static Parsed parse(final JsonNode changes, final UiProtocolType commInterface) {
        var parser = new ModelChangeParser(commInterface);
        parser.read(changes);
        return new Parsed(parser.changes, parser.problems);
    }

    private void read(final JsonNode root) {
        if (root.size() > MAX_CHANGES) {
            problems.add("한 번에 " + MAX_CHANGES + "개까지 바꿀 수 있습니다. " + root.size() + "개를 나눠서 요청해 주세요.");
            return;
        }
        var keys = new HashSet<List<String>>();
        for (int index = 0; index < root.size(); index++) {
            var change = change(root.get(index), (index + 1) + "번째 변경");
            if (change == null) continue;
            if (!keys.add(key(change))) {
                problems.add(ModelChangeText.target(ModelTable.find(change.node()),
                        new Key(change.workflowName(), change.type(), change.name())) + " 변경이 두 번 들어 있습니다. 하나로 합쳐 주세요.");
            }
            changes.add(change);
        }
    }

    private static List<String> key(final ModelChange change) {
        var key = new ArrayList<String>();
        key.add(change.node());
        key.add(change.workflowName());
        key.add(change.type());
        key.add(change.name());
        return key;
    }

    /** 형식이 틀리면 이유를 남기고 null을 돌려줍니다. */
    private ModelChange change(final JsonNode source, final String label) {
        if (!source.isObject() || !Set.copyOf(source.propertyNames()).equals(FIELDS)) {
            return rejected(label + "의 칸이 올바르지 않습니다.");
        }
        ModelChange.Op op = null;
        for (var candidate : ModelChange.Op.values()) {
            if (source.get("op").isString() && candidate.name().equals(source.get("op").asString())) op = candidate;
        }
        if (op == null) return rejected(label + "의 동작은 추가(ADD), 수정(SET), 삭제(REMOVE) 가운데 하나여야 합니다.");
        if (!source.get("node").isString() || !source.get("cells").isObject()) {
            return rejected(label + "의 칸이 올바르지 않습니다.");
        }
        String node = source.get("node").asString();
        var table = ModelTable.find(node);
        if (table == null) {
            return rejected(label + "의 종류를 알 수 없습니다.");
        }
        if (!ModelTable.nodes(commInterface).contains(node)) {
            return rejected("이 모델의 통신 방식(" + commInterface + ")에는 " + node + " 종류가 없습니다.");
        }
        var key = key(source, table, label);
        if (key == null) return null;
        String target = ModelChangeText.target(table, key);
        ModelChange.Like like = null;
        if (!source.get("like").isNull()) {
            if (op != ModelChange.Op.ADD) return rejected(target + "에는 본뜰 행을 적을 수 없습니다. 본뜨기는 추가할 때만 됩니다.");
            if (!source.get("like").isObject() || !Set.copyOf(source.get("like").propertyNames()).equals(LIKE_FIELDS)) {
                return rejected(target + "의 본뜰 행은 workflowName, type, name 칸으로 적어야 합니다.");
            }
            var liked = key(source.get("like"), table, label + "의 본뜰 행");
            if (liked == null) return null;
            like = new ModelChange.Like(liked.workflowName(), liked.type(), liked.name());
        }
        var cells = cells(source.get("cells"), table, target);
        if (cells == null) return null;
        if (op == ModelChange.Op.REMOVE && !cells.isEmpty()) {
            return rejected(target + " 삭제에는 값을 적을 수 없습니다.");
        }
        return new ModelChange(op, node, key.name(), key.workflowName(), key.type(), like, cells);
    }

    /** 행을 구분하는 이름을 읽습니다. 틀리면 이유를 남기고 null을 돌려줍니다. */
    private Key key(final JsonNode source, final ModelTable table, final String label) {
        String node = table.node();
        String name = source.get("name").isString() ? source.get("name").asString().trim() : "";
        if (name.isEmpty()) return invalid(label + "에 " + node + " 이름이 없습니다.");
        String workflowName = null;
        if (table.usesWorkflowName()) {
            workflowName = source.get("workflowName").isString() ? source.get("workflowName").asString().trim() : "";
            if (workflowName.isEmpty()) {
                return invalid(label + "에 " + (table == ModelTable.FLOW ? "workflow 업무" : "plc-register 소속 그룹") + " 이름(workflowName)이 없습니다.");
            }
        } else if (!source.get("workflowName").isNull()) {
            return invalid(label + "에 workflowName을 쓸 수 없습니다. workflow와 plc-register에만 씁니다.");
        }
        String type = null;
        if (table.usesType()) {
            type = source.get("type").isString() ? source.get("type").asString() : "";
            if (!VARIABLE_TYPES.contains(type)) {
                return invalid(label + "의 변수 종류(type)는 " + String.join(", ", VARIABLE_TYPES) + " 가운데 하나여야 합니다.");
            }
        } else if (!source.get("type").isNull()) {
            return invalid(label + "에 종류(type)를 쓸 수 없습니다. 종류는 variableides에만 씁니다.");
        }
        var key = new Key(workflowName, type, name);
        for (String part : key.parts()) {
            if (FORBIDDEN_IN_NAME.matcher(part).find()) return invalid(label + "의 " + node + " 이름에 쓸 수 없는 글자가 있습니다.");
            // 공통 저장소가 이름 길이를 UTF-16 단위로 셉니다.
            if (part.length() > table.maxNameLength()) {
                return invalid(ModelChangeText.target(table, key) + " 이름이 너무 깁니다. " + table.maxNameLength() + "자까지 쓸 수 있습니다.");
            }
        }
        return key;
    }

    private Map<String, String> cells(final JsonNode source, final ModelTable table, final String target) {
        var cells = new LinkedHashMap<String, String>();
        var columns = table.columns(commInterface).stream()
                .collect(Collectors.toMap(ModelColumn::name, column -> column, (first, same) -> first, LinkedHashMap::new));
        for (var cell : source.properties()) {
            String column = cell.getKey();
            if (!columns.containsKey(column)) {
                rejected(target + "에 없는 칸입니다. 쓸 수 있는 칸: " + String.join(", ", columns.keySet()));
                return null;
            }
            if (!cell.getValue().isString() && !cell.getValue().isNull()) {
                rejected(target + "의 " + column + " 값은 글자여야 합니다.");
                return null;
            }
            String value = cell.getValue().isNull() ? "" : cell.getValue().asString().trim();
            if (FORBIDDEN_IN_VALUE.matcher(value).find()) {
                rejected(target + "의 " + column + " 값에 쓸 수 없는 글자가 있습니다.");
                return null;
            }
            try {
                cells.put(column, value.isEmpty() ? null : columns.get(column).read(value));
            } catch (IllegalArgumentException invalid) {
                rejected(target + "의 " + column + " " + invalid.getMessage());
                return null;
            }
        }
        return cells;
    }

    private ModelChange rejected(final String problem) {
        problems.add(ModelChangeText.sentence(problem));
        return null;
    }

    private Key invalid(final String problem) {
        rejected(problem);
        return null;
    }
}
