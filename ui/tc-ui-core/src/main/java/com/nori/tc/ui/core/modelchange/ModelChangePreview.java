package com.nori.tc.ui.core.modelchange;

import java.util.List;

/** 변경 하나의 전과 후입니다. SET은 바뀌는 칸만, ADD와 REMOVE는 행의 모든 칸을 담습니다. */
public record ModelChangePreview(ModelChange.Op op, String node, String name, String workflowName, String type,
                                 List<Cell> cells) {
    public ModelChangePreview {
        cells = List.copyOf(cells);
    }

    public record Cell(String column, String before, String after) {}
}
