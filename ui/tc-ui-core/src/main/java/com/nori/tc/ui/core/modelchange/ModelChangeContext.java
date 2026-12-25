package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.model.UiModel;
import java.util.List;

/**
 * 변경안의 기준이 되는 지금의 모델입니다.
 *
 * @param version 편집본이 있으면 편집본, 없으면 최신 버전
 * @param editOwner 편집본을 가진 사람의 로그인 이름이며, 다른 사람이 편집 중일 때만 있습니다.
 * @param nodes 모델의 통신 방식이 쓰는 상세 종류
 * @param equipmentCount {@code version}에 연결된 설비 수
 */
public record ModelChangeContext(UiModel version, MatchedBy matchedBy, EditState editState, String editOwner,
                                 List<String> nodes, ModelContent content, int equipmentCount) {
    public enum MatchedBy { MODEL_NAME, EQUIPMENT }

    /** MINE·NONE일 때만 변경안을 만들 수 있습니다. */
    public enum EditState { MINE, OTHER, NONE, ROOT_ONLY, DEPRECATED }
}
