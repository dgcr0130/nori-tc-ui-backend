package com.nori.tc.ui.core.modelchange;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 모델 표의 행 하나를 바꾸는 요청입니다. 이름과 값은 저장할 때와 같이 앞뒤 공백이 없고, 빈 값은 null입니다.
 *
 * @param cells 요청에 적은 칸만 담습니다.
 */
public record ModelChange(Op op, String node, String name, String workflowName, String type, Map<String, String> cells) {
    public enum Op { ADD, SET, REMOVE }

    public ModelChange {
        cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
    }
}
