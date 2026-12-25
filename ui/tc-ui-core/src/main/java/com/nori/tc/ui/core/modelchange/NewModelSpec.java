package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * 새 모델을 만드는 요청입니다. {@code changes}를 뺀 칸은 적지 않았으면 null입니다.
 *
 * @param changes 변경의 JSON 배열이며, 비어 있을 수 있습니다. 통신 방식을 정한 뒤에 읽습니다.
 */
record NewModelSpec(UiProtocolType commInterface, String maker, String suffix, String copyFrom, String copyVersion, JsonNode changes) {
    private static final Set<String> FIELDS = Set.of("commInterface", "maker", "suffix", "copyFrom", "copyVersion", "changes");
    private static final List<String> PROTOCOLS = Arrays.stream(UiProtocolType.values()).map(Enum::name).toList();
    private static final int MAX_MAKER_LENGTH = 32;

    /** 만들 수 없는 요청입니다. 문구는 사용자가 읽을 이유입니다. */
    static final class Refused extends RuntimeException {
        Refused(final String reason) { super(reason); }
    }

    /** @throws Refused 형식이 틀렸을 때 */
    static NewModelSpec parse(final String text) {
        JsonNode root;
        try {
            root = ModelChangeParser.JSON.readTree(text);
        } catch (JacksonException invalid) {
            throw new Refused("새 모델 요청의 형식이 올바르지 않습니다.");
        }
        if (!root.isObject() || !Set.copyOf(root.propertyNames()).equals(FIELDS)) {
            throw new Refused("새 모델 요청에는 " + FIELDS.stream().sorted().collect(Collectors.joining(", ")) + " 칸이 빠짐없이 있어야 하고 다른 칸은 없어야 합니다.");
        }
        if (!root.get("changes").isArray()) throw new Refused("changes 값은 JSON 배열이어야 합니다. 바꿀 것이 없으면 빈 배열로 적어 주세요.");
        String protocol = text(root, "commInterface");
        if (protocol != null && !PROTOCOLS.contains(protocol)) {
            throw new Refused("통신 방식(commInterface)은 " + String.join(", ", PROTOCOLS) + " 가운데 하나여야 합니다.");
        }
        String maker = text(root, "maker");
        // 공통 저장소가 길이를 UTF-16 단위로 셉니다.
        if (maker != null && maker.length() > MAX_MAKER_LENGTH) {
            throw new Refused("제조사(maker)가 너무 깁니다. " + MAX_MAKER_LENGTH + "자까지 쓸 수 있습니다.");
        }
        return new NewModelSpec(protocol == null ? null : UiProtocolType.valueOf(protocol), maker, text(root, "suffix"),
                text(root, "copyFrom"), text(root, "copyVersion"), root.get("changes"));
    }

    private static String text(final JsonNode root, final String field) {
        JsonNode value = root.get(field);
        if (value.isNull()) return null;
        if (!value.isString()) throw new Refused(field + " 값은 글자이거나 null이어야 합니다.");
        String text = value.asString().trim();
        checkCharacters(field, text);
        return text.isEmpty() ? null : text;
    }

    static void checkCharacters(final String field, final String text) {
        if (ModelChangeParser.FORBIDDEN_IN_NAME.matcher(text).find()) throw new Refused(field + " 값에 쓸 수 없는 글자가 있습니다.");
    }
}
