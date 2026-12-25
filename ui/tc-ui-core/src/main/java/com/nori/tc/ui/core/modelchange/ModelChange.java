package com.nori.tc.ui.core.modelchange;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 모델 표의 행 하나를 바꾸는 요청입니다. 이름과 값은 저장할 때와 같이 앞뒤 공백이 없고, 빈 값은 null입니다.
 *
 * @param workflowName Flow의 업무 이름이나 PLC 레지스터의 소속 그룹 이름이며, 다른 종류는 null입니다.
 * @param type 변수 ID의 종류이며, 다른 종류는 null입니다.
 * @param like 새 행이 본뜰 행이며, 본뜨지 않으면 null입니다.
 * @param cells 요청에 적은 칸만 담습니다.
 */
public record ModelChange(Op op, String node, String name, String workflowName, String type, Like like, Map<String, String> cells) {
    public enum Op { ADD, SET, REMOVE }

    /** 같은 모델의 같은 종류에 있는 행입니다. */
    public record Like(String workflowName, String type, String name) {}

    public ModelChange {
        cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
    }
}
