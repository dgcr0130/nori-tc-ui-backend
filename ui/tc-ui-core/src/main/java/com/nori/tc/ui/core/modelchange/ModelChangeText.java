package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 거절 이유와 경고에 넣는 이름입니다. AI 도구가 내보내는 글은 256자까지이므로 이름을 줄여 문장을 그 안에 맞춥니다. */
final class ModelChangeText {
    private static final int MAX_NAME = 60;
    /** 업무와 메시지처럼 이름이 둘 이상이면 하나를 이만큼까지 적습니다. */
    private static final int MAX_NAME_PART = 40;
    private static final int MAX_NAMES = 120;
    private static final int MAX_SENTENCE = 256;
    private static final Pattern CONTROL = Pattern.compile("\\p{Cc}");

    private ModelChangeText() {}

    static String target(final ModelTable table, final ModelRow.Key key) {
        return table.node() + " '" + name(key) + "'";
    }

    /** 화면의 카드처럼 업무·종류·이름을 빗금으로 잇습니다. */
    static String name(final ModelRow.Key key) {
        var parts = key.parts();
        return parts.stream().map(part -> cut(part, parts.size() == 1 ? MAX_NAME : MAX_NAME_PART)).collect(Collectors.joining(" / "));
    }

    static String name(final String name) { return cut(name, MAX_NAME); }

    /** 다른 규칙이 만든 이유를 붙인 문장도 AI 도구가 내보낼 수 있는 길이에 맞춥니다. */
    static String sentence(final String text) { return cut(text, MAX_SENTENCE); }

    private static String cut(final String text, final int max) {
        String shown = CONTROL.matcher(text).replaceAll(" ");
        return shown.codePointCount(0, shown.length()) <= max ? shown : shown.substring(0, shown.offsetByCodePoints(0, max - 1)) + "…";
    }

    /** 앞에서부터 들어가는 만큼 적고 나머지는 수로 적습니다. */
    static String names(final List<String> names) {
        var shown = new ArrayList<String>();
        int length = 0;
        for (String name : names) {
            String next = name(name);
            length += next.codePointCount(0, next.length()) + 2;
            if (length > MAX_NAMES && !shown.isEmpty()) break;
            shown.add(next);
        }
        String joined = String.join(", ", shown);
        return shown.size() == names.size() ? joined : joined + " 외 " + (names.size() - shown.size()) + "개";
    }

    /** 화면에 있는 상세 종류이면 참입니다. */
    static boolean isNode(final String node) {
        return Arrays.stream(UiProtocolType.values()).anyMatch(type -> ModelTable.nodes(type).contains(node));
    }
}
