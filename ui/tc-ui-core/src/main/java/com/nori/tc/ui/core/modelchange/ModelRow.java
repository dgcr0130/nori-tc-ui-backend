package com.nori.tc.ui.core.modelchange;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * 모델 표의 행 하나입니다.
 *
 * @param id 저장할 때 유지해야 하는 행의 키이며, 새 행이거나 키를 유지하지 않는 종류이면 null입니다.
 * @param cells 그 종류의 모든 칸입니다. 값이 없는 칸은 null입니다.
 */
record ModelRow(Key key, Long id, Map<String, String> cells) {

    /** 한 종류 안에서 행을 구분하는 이름입니다. 쓰지 않는 부분은 null입니다. */
    record Key(String workflowName, String type, String name) {
        List<String> parts() { return Stream.of(workflowName, type, name).filter(Objects::nonNull).toList(); }
    }

    ModelRow {
        cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells));
    }

    /** @param namesAndValues 칸 이름과 값을 번갈아 적습니다. */
    static ModelRow of(final Key key, final Long id, final String... namesAndValues) {
        var cells = new LinkedHashMap<String, String>();
        for (int index = 0; index < namesAndValues.length; index += 2) cells.put(namesAndValues[index], namesAndValues[index + 1]);
        return new ModelRow(key, id, cells);
    }

    String cell(final String column) { return cells.get(column); }

    ModelRow with(final Map<String, String> changed) {
        var merged = new LinkedHashMap<>(cells);
        merged.putAll(changed);
        return new ModelRow(key, id, merged);
    }
}
