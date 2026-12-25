package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelflow.ModelDetailWorkflowJsonSupport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 변경안에 적을 수 있는 칸 하나와 그 값의 규칙입니다.
 *
 * @param maxLength 저장할 수 있는 길이
 * @param utf16 공통 저장소가 길이를 UTF-16 단위로 다시 세는 칸이면 참입니다. 다른 칸은 DB가 글자 단위로 셉니다.
 * @param required 비워 둘 수 없으면 참
 * @param defaultValue 새 행에서 적지 않았을 때의 값이며, 없으면 null입니다. 비워 둘 수 없는 칸은 비워도 이 값입니다.
 * @param canonical 값을 저장하는 모양으로 바꾸거나, 저장할 수 없으면 이유를 가진 IllegalArgumentException을 냅니다.
 */
record ModelColumn(String name, int maxLength, boolean utf16, boolean required, String defaultValue, UnaryOperator<String> canonical) {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final Set<String> FIELD_KEYS = Set.of("name", "var", "required");

    static ModelColumn text(final String name, final int maxLength) {
        return new ModelColumn(name, maxLength, false, false, null, value -> value);
    }

    static ModelColumn oneOf(final String name, final String... values) {
        return text(name, Integer.MAX_VALUE).checked(value -> {
            if (List.of(values).contains(value)) return value;
            throw new IllegalArgumentException("값은 " + String.join(", ", values) + " 가운데 하나여야 합니다.");
        });
    }

    ModelColumn countedInUtf16() { return new ModelColumn(name, maxLength, true, required, defaultValue, canonical); }

    ModelColumn notEmpty() { return new ModelColumn(name, maxLength, utf16, true, defaultValue, canonical); }

    ModelColumn orElse(final String value) { return new ModelColumn(name, maxLength, utf16, true, value, canonical); }

    /** 새 행에서 적지 않으면 이 값이고, 비운다고 적으면 빈 값입니다. */
    ModelColumn unlessWritten(final String value) { return new ModelColumn(name, maxLength, utf16, required, value, canonical); }

    ModelColumn checked(final UnaryOperator<String> check) {
        return new ModelColumn(name, maxLength, utf16, required, defaultValue, check);
    }

    /** 비어 있지 않은 값을 저장하는 모양으로 바꿉니다. 내용이 없는 목록은 null입니다. */
    String read(final String value) {
        int length = utf16 ? value.length() : value.codePointCount(0, value.length());
        if (length > maxLength) throw new IllegalArgumentException("값이 너무 깁니다. " + maxLength + "자까지 쓸 수 있습니다.");
        return canonical.apply(value);
    }

    /** 저장할 때 대문자로 바꾸는 코드값입니다. 쓸 수 있는 값인지는 상세 저장 포트가 확인합니다. */
    static ModelColumn code(final String name) {
        return text(name, 20).checked(value -> value.toUpperCase(Locale.ROOT));
    }

    static ModelColumn integer(final String name, final int min, final int max) {
        return text(name, Integer.MAX_VALUE).checked(value -> {
            try {
                int number = Integer.parseInt(value);
                if (number >= min && number <= max) return Integer.toString(number);
            } catch (NumberFormatException notInteger) {
                // 아래에서 범위를 벗어난 수와 같은 이유로 거절합니다.
            }
            throw new IllegalArgumentException("값은 " + min + "부터 " + max + "까지의 정수여야 합니다.");
        });
    }

    static ModelColumn decimal(final String name) {
        return text(name, Integer.MAX_VALUE).checked(value -> {
            try {
                double number = Double.parseDouble(value);
                if (Double.isFinite(number)) return Double.toString(number);
            } catch (NumberFormatException notNumber) {
                // 아래에서 유한하지 않은 수와 같은 이유로 거절합니다.
            }
            throw new IllegalArgumentException("값은 숫자여야 합니다.");
        });
    }

    static String workflowFilter(final String value) {
        return validated(value, ModelDetailWorkflowJsonSupport::validateWorkflowFilter);
    }

    static String actionDataIndex(final String value) {
        return validated(value, ModelDetailWorkflowJsonSupport::validateActionDataIndex);
    }

    /** 화면 저장과 같은 검증이며, 저장하는 글은 받은 그대로입니다. */
    private static String validated(final String value, final Consumer<String> validate) {
        try {
            validate.accept(value);
            return value;
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("값이 올바르지 않습니다. " + invalid.getMessage(), invalid);
        } catch (JacksonException notText) {
            throw new IllegalArgumentException("값이 올바르지 않습니다. 글자를 적을 곳에 다른 모양의 값이 있습니다.", notText);
        }
    }

    /** 연결에는 순서가 없으므로 같은 이름을 합치고 이름순으로 둡니다. */
    static String dcopItems(final String value) {
        var names = new ArrayList<String>();
        JsonNode root = json(value);
        if (root == null || !root.isArray()) throw new IllegalArgumentException("값은 DCOP 항목 이름의 JSON 배열이어야 합니다.");
        for (JsonNode name : root) {
            if (!name.isString() || name.asString().isBlank()) {
                throw new IllegalArgumentException("값은 DCOP 항목 이름의 JSON 배열이어야 합니다.");
            }
            names.add(name.asString().trim());
        }
        return names(names);
    }

    static String names(final List<String> names) {
        return names.isEmpty() ? null : JSON.writeValueAsString(new TreeSet<>(names));
    }

    static List<String> names(final String json) {
        return json == null ? List.of() : json(json).valueStream().map(JsonNode::asString).toList();
    }

    /** MDF 필드 목록의 형식만 봅니다. 이름 중복은 MDF 실행 규칙이 확인합니다. */
    static String mdfFields(final String value) {
        JsonNode root = json(value);
        if (root == null || !root.isArray()) throw invalidFields();
        var fields = new ArrayList<MdfDocument.Field>();
        for (JsonNode field : root) {
            if (!field.isObject() || !Set.copyOf(field.propertyNames()).equals(FIELD_KEYS) || !field.get("name").isString()
                    || !field.get("var").isString() || !field.get("required").isBoolean()
                    || field.get("name").asString().isBlank() || field.get("var").asString().isBlank()) throw invalidFields();
            fields.add(new MdfDocument.Field(field.get("name").asString().trim(), field.get("var").asString().trim(),
                    field.get("required").asBoolean()));
        }
        return fields(fields);
    }

    static String fields(final List<MdfDocument.Field> fields) {
        return fields.isEmpty() ? null : JSON.writeValueAsString(fields.stream().map(field -> {
            Map<String, Object> cells = new LinkedHashMap<>();
            cells.put("name", field.name());
            cells.put("var", field.variable());
            cells.put("required", field.required());
            return cells;
        }).toList());
    }

    static List<MdfDocument.Field> fields(final String json) {
        return json == null ? List.of() : json(json).valueStream().map(field -> new MdfDocument.Field(field.get("name").asString(),
                field.get("var").asString(), field.get("required").asBoolean())).toList();
    }

    private static IllegalArgumentException invalidFields() {
        return new IllegalArgumentException("값은 [{\"name\":글자,\"var\":글자,\"required\":참·거짓}] 모양의 JSON 배열이어야 합니다.");
    }

    /** JSON이 아니면 null입니다. */
    private static JsonNode json(final String text) {
        try {
            return JSON.readTree(text);
        } catch (JacksonException invalid) {
            return null;
        }
    }
}
