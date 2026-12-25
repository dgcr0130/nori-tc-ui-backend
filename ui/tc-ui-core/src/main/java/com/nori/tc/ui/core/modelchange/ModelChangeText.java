package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/** 거절 이유와 경고에 넣는 이름입니다. AI 도구가 내보내는 글은 256자까지이므로 이름을 줄여 문장을 그 안에 맞춥니다. */
final class ModelChangeText {
    private static final int MAX_NAME = 60;
    private static final int MAX_NAMES = 120;
    private static final Pattern CONTROL = Pattern.compile("\\p{Cc}");

    private ModelChangeText() {}

    static String target(final String node, final String name) {
        return node + " '" + name(name) + "'";
    }

    static String name(final String name) {
        String shown = CONTROL.matcher(name).replaceAll(" ");
        return shown.codePointCount(0, shown.length()) <= MAX_NAME ? shown
                : shown.substring(0, shown.offsetByCodePoints(0, MAX_NAME - 1)) + "…";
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
