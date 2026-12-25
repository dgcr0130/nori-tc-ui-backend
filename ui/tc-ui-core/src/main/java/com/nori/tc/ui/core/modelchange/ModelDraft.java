package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.ModelChange.Op;
import com.nori.tc.ui.core.modelchange.ModelRow.Key;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 변경을 모두 합친 뒤의 모델입니다. 제안할 때의 검사와 적용할 때의 저장이 같은 결과를 씁니다.
 * 할 수 없는 변경은 합치지 않고 {@link #problems()}에 이유를 남깁니다.
 */
final class ModelDraft {

    /** @param before 새 행이면 null, @param after 지운 행이면 null */
    record Applied(ModelChange change, ModelTable table, ModelRow before, ModelRow after) {
        Key key() { return before == null ? after.key() : before.key(); }

        /** 이 변경이 값을 새로 정하는 칸이면 참입니다. 그대로 둔 칸의 끊어진 이름은 이번 변경의 탓이 아닙니다. */
        boolean sets(final String column) {
            return after != null && (before == null || !Objects.equals(stored(before.cell(column)), stored(after.cell(column))));
        }
    }

    private final UiProtocolType commInterface;
    private final Map<ModelTable, Map<Key, ModelRow>> rows = new EnumMap<>(ModelTable.class);
    private final List<Applied> applied = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();
    /** 그룹을 지워 함께 지워지는 레지스터의 이름입니다. */
    private final Map<String, List<String>> droppedRegisters = new LinkedHashMap<>();
    private final ModelContent.Mdf mdf;
    private MdfDocument document;

    private ModelDraft(final ModelContent content, final UiProtocolType commInterface) {
        this.commInterface = commInterface;
        this.mdf = content.mdf().orElse(null);
        this.document = mdf == null ? null : mdf.document();
        for (var table : ModelTable.values()) {
            rows.put(table, table.rows(content).stream()
                    .collect(Collectors.toMap(ModelRow::key, row -> row, (first, same) -> first, LinkedHashMap::new)));
        }
    }

    static ModelDraft of(final ModelContent content, final UiProtocolType commInterface, final List<ModelChange> changes) {
        var draft = new ModelDraft(content, commInterface);
        var original = new EnumMap<ModelTable, Map<Key, ModelRow>>(ModelTable.class);
        draft.rows.forEach((table, rows) -> original.put(table, Map.copyOf(rows)));
        for (var change : changes) {
            try {
                draft.applied.add(draft.apply(change, ModelTable.find(change.node()), original));
            } catch (IllegalArgumentException impossible) {
                draft.problems.add(ModelChangeText.sentence(impossible.getMessage()));
            }
        }
        if (draft.changed(ModelTable.MDF) && draft.document.messages().isEmpty()) {
            draft.problems.add("MDF에는 메시지가 하나 이상 있어야 합니다. 마지막 메시지는 지울 수 없습니다.");
        }
        if (draft.changed(ModelTable.PLC_GROUP)) draft.dropRegistersWithoutGroup();
        draft.applied.forEach(draft::checkReferences);
        return draft;
    }

    List<Applied> applied() { return List.copyOf(applied); }

    List<String> problems() { return List.copyOf(problems); }

    boolean changed(final ModelTable table) { return applied.stream().anyMatch(change -> change.table() == table); }

    /** 바꾸지 않은 행은 값과 순서가 그대로이고, 새 행은 뒤에 있습니다. */
    List<ModelRow> rows(final ModelTable table) { return List.copyOf(rows.get(table).values()); }

    /** 바꾼 그룹이며, 레지스터를 바꾸면 모든 레지스터를 다시 저장하므로 레지스터가 있는 그룹 전부입니다. */
    List<ModelRow> plcGroupsToCheck() {
        var names = applied.stream().filter(one -> one.table() == ModelTable.PLC_GROUP).map(one -> one.key().name())
                .collect(Collectors.toSet());
        if (changed(ModelTable.PLC_REGISTER)) rows.get(ModelTable.PLC_REGISTER).keySet().forEach(key -> names.add(key.workflowName()));
        return rows(ModelTable.PLC_GROUP).stream().filter(row -> names.contains(row.key().name())).toList();
    }

    String mdfName() { return mdf.name(); }

    byte[] mdfFile() { return document.bytes(); }

    List<ModelChangePreview> preview() {
        return applied.stream().map(one -> {
            var cells = new ArrayList<ModelChangePreview.Cell>();
            for (var column : one.table().columns(commInterface)) {
                if (one.change().op() == Op.SET && !one.sets(column.name())) continue;
                cells.add(new ModelChangePreview.Cell(column.name(), one.before() == null ? null : one.before().cell(column.name()),
                        one.after() == null ? null : one.after().cell(column.name())));
            }
            return new ModelChangePreview(one.change().op(), one.table().node(), one.key().name(), one.key().workflowName(),
                    one.key().type(), cells);
        }).toList();
    }

    private Applied apply(final ModelChange change, final ModelTable table, final Map<ModelTable, Map<Key, ModelRow>> original) {
        var key = new Key(change.workflowName(), change.type(), change.name());
        if (table == ModelTable.MDF && document == null) {
            throw new IllegalArgumentException(mdf == null ? "이 모델에는 MDF 파일이 없습니다. 모델 화면에서 MDF 파일을 먼저 올려 주세요."
                    : "지금 MDF 파일을 읽지 못해 바꿀 수 없습니다. " + mdf.problem());
        }
        var before = rows.get(table).get(key);
        if ((before != null) == (change.op() == Op.ADD)) {
            throw new IllegalArgumentException(table.node() + "에 '" + ModelChangeText.name(key) + "' 이름이 "
                    + (before != null ? "이미 있습니다." : "없습니다."));
        }
        var after = switch (change.op()) {
            case ADD -> added(change, table, key, original.get(table));
            case SET -> before.with(change.cells());
            case REMOVE -> null;
        };
        if (after != null) after = completed(change, table, after);
        var result = new Applied(change, table, before, after);
        if (change.op() == Op.SET && table.columns(commInterface).stream().noneMatch(column -> result.sets(column.name()))) {
            throw new IllegalArgumentException(ModelChangeText.target(table, key) + " 값은 바뀌는 것이 없습니다.");
        }
        if (table == ModelTable.MDF) editMdf(result);
        if (after == null) rows.get(table).remove(key);
        else rows.get(table).put(key, after);
        return result;
    }

    private ModelRow added(final ModelChange change, final ModelTable table, final Key key, final Map<Key, ModelRow> original) {
        ModelRow source = null;
        if (change.like() != null) {
            var like = new Key(change.like().workflowName(), change.like().type(), change.like().name());
            source = original.get(like);
            if (source == null) throw new IllegalArgumentException("본뜰 " + ModelChangeText.target(table, like) + " 행이 없습니다.");
        }
        var cells = new LinkedHashMap<String, String>();
        for (var column : table.columns(commInterface)) {
            cells.put(column.name(), source == null ? column.defaultValue() : stored(source.cell(column.name())));
        }
        cells.putAll(change.cells());
        return new ModelRow(key, null, cells);
    }

    /** 비울 수 없는 칸이 비었으면 기본값을 넣고, 기본값이 없으면 거절합니다. */
    private ModelRow completed(final ModelChange change, final ModelTable table, final ModelRow row) {
        var filled = new LinkedHashMap<String, String>();
        for (var column : table.columns(commInterface)) {
            boolean decided = change.op() == Op.ADD || change.cells().containsKey(column.name());
            if (!column.required() || !decided || row.cell(column.name()) != null) continue;
            if (change.op() != Op.ADD || column.defaultValue() == null) {
                throw new IllegalArgumentException(ModelChangeText.target(table, row.key()) + "의 " + column.name() + " 값은 비울 수 없습니다.");
            }
            filled.put(column.name(), column.defaultValue());
        }
        if (table == ModelTable.MDF && row.cell("output") == null) {
            filled.put("output", MdfDocument.defaultOutput(row.cell("target")));
        }
        return row.with(filled);
    }

    private void editMdf(final Applied one) {
        try {
            if (one.after() == null) {
                document = document.remove(one.key().name());
                return;
            }
            var message = new MdfDocument.Message(one.key().name(), one.after().cell("target"), one.after().cell("output"),
                    one.after().cell("template"), ModelColumn.fields(one.after().cell("fields")));
            document = one.before() == null ? document.add(message) : document.replace(message);
        } catch (IllegalArgumentException refused) {
            throw new IllegalArgumentException(ModelChangeText.target(one.table(), one.key()) + " 메시지를 저장할 수 없습니다. "
                    + refused.getMessage(), refused);
        }
    }

    /** DB는 그룹을 지우면 그 레지스터도 지웁니다. */
    private void dropRegistersWithoutGroup() {
        var groups = names(ModelTable.PLC_GROUP);
        rows.get(ModelTable.PLC_REGISTER).keySet().removeIf(key -> !groups.contains(key.workflowName())
                && droppedRegisters.computeIfAbsent(key.workflowName(), group -> new ArrayList<>()).add(key.name()));
    }

    /** 화면이 목록에서만 고르게 하는 이름이 합친 뒤의 모델에 없으면 거절합니다. */
    private void checkReferences(final Applied one) {
        if (one.after() == null) return;
        if (one.table() == ModelTable.PLC_REGISTER) {
            missing(one, "그룹", "plc-group", one.key().workflowName(), names(ModelTable.PLC_GROUP));
        }
        if (one.table() == ModelTable.DCOP && one.sets("eventId")) {
            missing(one, "eventId", "eventides", one.after().cell("eventId"), names(ModelTable.EVENT));
        }
        if (one.table() != ModelTable.FLOW) return;
        if (one.before() == null) missing(one, "메시지", "메시지 목록", one.key().name(), messages());
        if (one.sets("eventId")) missing(one, "eventId", "eventides", one.after().cell("eventId"), names(ModelTable.EVENT));
        if (one.sets("dcopItems")) {
            for (String item : ModelColumn.names(one.after().cell("dcopItems"))) {
                missing(one, "dcopItems", "dcop-itemes", item, names(ModelTable.DCOP));
            }
        }
        if (one.sets("actionDataIndex")) {
            String template = ModelContent.mdfTemplateName(one.after().cell("actionDataIndex"));
            if (template != null && mdf != null && mdf.document() == null) {
                problems.add(ModelChangeText.sentence("MDF 파일을 읽지 못해 mdfTemplateName '" + ModelChangeText.name(template)
                        + "'이 있는지 확인할 수 없습니다. " + mdf.problem()));
            } else {
                missing(one, "mdfTemplateName", "MDF", template, names(ModelTable.MDF));
            }
        }
    }

    private void missing(final Applied one, final String column, final String where, final String name, final Set<String> known) {
        if (name == null || known.contains(name)) return;
        problems.add(ModelChangeText.sentence(ModelChangeText.target(one.table(), one.key()) + "에 적은 " + column + " '"
                + ModelChangeText.name(name) + "'이 " + where + "에 없습니다."));
    }

    /** 저장할 수는 있지만 사용자가 알아야 하는 것입니다. */
    List<String> warnings() {
        var warnings = new ArrayList<String>();
        for (var one : applied) {
            if (one.change().op() == Op.REMOVE) removed(one).ifPresent(warnings::add);
            else unlisted(one).ifPresent(warnings::add);
            if (one.change().op() == Op.ADD && one.table().communicationMessage() && flowsOf(one.key().name()).isEmpty()) {
                warnings.add("새 " + ModelChangeText.target(one.table(), one.key())
                        + " 메시지를 처리하는 Flow가 없습니다. Flow를 만들기 전에는 이 메시지를 받아도 처리하지 않습니다.");
            }
            if (one.table() == ModelTable.PLC_GROUP && one.change().like() != null) {
                warnings.add("새 " + ModelChangeText.target(one.table(), one.key()) + "은(는) '" + ModelChangeText.name(one.change().like().name())
                        + "' 그룹의 설정만 본뜹니다. 그 그룹의 레지스터는 따라오지 않습니다.");
            }
            if (one.table() == ModelTable.DCOP && one.sets("collectionRule") && one.after().cell("collectionRule") == null) {
                warnings.add(ModelChangeText.target(one.table(), one.key()) + "의 collectionRule이 비어 있어 업무 서버가 이 항목을 수집하지 않습니다.");
            }
            if (one.change().op() == Op.SET && one.table() == ModelTable.MDF) {
                String target = ModelChangeText.target(one.table(), one.key());
                if (mdf.document().shorthand(one.key().name())) {
                    warnings.add(target + " 메시지는 축약 형식이라 message 태그를 쓰는 명시 형식으로 바꿔 저장합니다.");
                }
                if (mdf.document().losesContent(one.key().name())) {
                    warnings.add(target + " 메시지 안에 있는 주석이나 업무 서버가 쓰지 않는 내용은 저장하면 없어집니다.");
                }
            }
        }
        return warnings;
    }

    private Optional<String> removed(final Applied one) {
        String name = one.key().name();
        String target = ModelChangeText.target(one.table(), one.key());
        if (one.table().message()) {
            var flows = messages().contains(name) ? List.<String>of() : flowsOf(name);
            return flows.isEmpty() ? Optional.empty() : Optional.of("지우려는 " + target + " 메시지를 쓰는 Flow가 있습니다. 업무 "
                    + ModelChangeText.names(flows) + "의 Flow를 함께 확인해 주세요.");
        }
        if (one.table() == ModelTable.PLC_GROUP) {
            var registers = droppedRegisters.getOrDefault(name, List.of());
            return registers.isEmpty() ? Optional.empty() : Optional.of("지우려는 " + target + "의 레지스터 " + registers.size()
                    + "개도 함께 지워집니다: " + ModelChangeText.names(registers) + ".");
        }
        var users = switch (one.table()) {
            // 종류가 다른 같은 ID가 남아 있으면 가리키는 이름은 끊어지지 않습니다.
            case VARIABLE -> names(ModelTable.VARIABLE).contains(name) ? List.<String>of() : Stream.concat(
                    users(ModelTable.REPORT, row -> ModelContent.ids(row.cell("variableId")), name),
                    users(ModelTable.DCOP, row -> single(row.cell("variableId")), name)).toList();
            case REPORT -> users(ModelTable.EVENT, row -> ModelContent.ids(row.cell("reportId")), name).toList();
            case EVENT -> Stream.concat(users(ModelTable.FLOW, row -> single(row.cell("eventId")), name),
                    users(ModelTable.DCOP, row -> single(row.cell("eventId")), name)).toList();
            case DCOP -> users(ModelTable.FLOW, row -> ModelColumn.names(row.cell("dcopItems")), name).toList();
            case MDF -> users(ModelTable.FLOW, row -> single(ModelContent.mdfTemplateName(row.cell("actionDataIndex"))), name).toList();
            default -> List.<String>of();
        };
        return users.isEmpty() ? Optional.empty() : Optional.of("지우려는 " + target + "을(를) 쓰는 곳이 있습니다: "
                + ModelChangeText.names(users) + ". " + (one.table() == ModelTable.DCOP ? "그 Flow와의 연결도 함께 없어집니다."
                : "함께 확인해 주세요."));
    }

    /** 화면이 자유롭게 적게 하는 칸이므로 목록에 없는 이름도 저장합니다. 변수 목록이 없는 통신 방식에서는 확인하지 않습니다. */
    private Optional<String> unlisted(final Applied one) {
        String column = switch (one.table()) {
            case REPORT, DCOP -> "variableId";
            case EVENT -> "reportId";
            default -> null;
        };
        if (column == null || !one.sets(column) || commInterface != UiProtocolType.SECS) return Optional.empty();
        var listed = one.table() == ModelTable.EVENT ? ModelTable.REPORT : ModelTable.VARIABLE;
        var written = one.table() == ModelTable.DCOP ? single(one.after().cell(column)) : ModelContent.ids(one.after().cell(column));
        var unknown = written.stream().filter(id -> !names(listed).contains(id)).distinct().toList();
        return unknown.isEmpty() ? Optional.empty() : Optional.of(ModelChangeText.target(one.table(), one.key()) + "의 " + column
                + "에 적은 이름이 " + listed.node() + "에 없습니다: " + ModelChangeText.names(unknown) + ". 이름을 확인해 주세요.");
    }

    private interface References { Collection<String> of(ModelRow row); }

    private Stream<String> users(final ModelTable table, final References references, final String name) {
        return rows.get(table).values().stream().filter(row -> references.of(row).contains(name))
                .map(row -> table.node() + " " + ModelChangeText.name(row.key()));
    }

    /** 메시지를 처리하는 Flow의 업무 이름입니다. */
    private List<String> flowsOf(final String message) {
        return rows.get(ModelTable.FLOW).keySet().stream().filter(key -> message.equals(key.name())).map(Key::workflowName).toList();
    }

    /** Flow가 고를 수 있는 메시지입니다. */
    private Set<String> messages() {
        return Stream.of(commInterface == UiProtocolType.SOCKET ? ModelTable.SOCKET_MESSAGE : ModelTable.SECS_MESSAGE, ModelTable.MES_MESSAGE)
                .flatMap(table -> names(table).stream()).collect(Collectors.toSet());
    }

    private Set<String> names(final ModelTable table) {
        return rows.get(table).keySet().stream().map(Key::name).collect(Collectors.toSet());
    }

    private static List<String> single(final String name) { return name == null ? List.of() : List.of(name); }

    /** 상세 저장이 값을 저장하는 모양입니다. */
    private static String stored(final String value) { return value == null || value.trim().isEmpty() ? null : value.trim(); }
}
