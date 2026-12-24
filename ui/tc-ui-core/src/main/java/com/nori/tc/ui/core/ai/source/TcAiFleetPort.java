package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 여러 설비의 지금 현황을 한꺼번에 읽는 경계입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다. */
public interface TcAiFleetPort {
    /** 항목 하나에 담는 설비 ID의 최대 수입니다. 공개 투영이 목록 필드에 허용하는 수와 같습니다. */
    int MAX_EQP_IDS = 100;

    /**
     * 설비 하나를 조회하는 도구가 상태 값을 주지 않는 설비의 묶음입니다. 원천에 없는 이름이지만, 이 설비를 빼면
     * 묶음의 합이 전체 대수와 달라지고 다른 상태에 넣으면 관측하지 않은 상태를 말하게 되어 따로 둡니다.
     */
    String NOT_REPORTED = "NOT_REPORTED";

    /**
     * 범위에 있는 모든 설비의 대수와 묶음별 설비 목록입니다. 사용하지 않는 설비도 셉니다.
     * 전체 대수가 맨 앞이고 묶음은 {@link Grouping} 순서, 그 안에서는 상태 이름과 설비 ID 오름차순입니다.
     * 설비가 없으면 EMPTY이고, 상태를 읽지 못한 묶음은 빼고 그 묶음의 {@link Grouping#field()}를 누락 사유로 알립니다.
     *
     * @param scope 라인 코드이거나 전체를 뜻하는 {@code ALL}
     */
    TcAiSourceResult<Entry> overview(String scope, Instant deadline);

    /** 설비를 묶는 기준입니다. */
    enum Grouping {
        CONNECTION("byConnection"), EQP_STATE("byEqpState"), INTERFACE("byInterface"), USE("byUse");

        private final String field;

        Grouping(String field) { this.field = field; }

        /** 계약 필드의 앞 이름입니다. */
        public String field() { return field; }
    }

    /** 전체 대수 또는 묶음 한 조각입니다. */
    sealed interface Entry extends TcAiSourceItem permits Summary, Group {}

    /** @param lineCodes 범위의 설비가 속한 라인 코드이며 오름차순입니다. */
    record Summary(String ref, long count, List<String> lineCodes) implements Entry {
        public Summary {
            TcAiSourceItem.requireRef(ref);
            lineCodes = List.copyOf(lineCodes);
        }
    }

    /**
     * 상태가 같은 설비입니다. {@link #MAX_EQP_IDS}대를 넘으면 여러 조각으로 이어집니다.
     *
     * @param count 이 상태의 전체 대수입니다. 두 번 세지 않도록 첫 조각에만 있고 나머지는 null입니다.
     */
    record Group(String ref, Grouping grouping, String state, Long count, List<String> eqpIds) implements Entry {
        public Group {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(grouping, "묶는 기준은 필수입니다.");
            Objects.requireNonNull(state, "묶음의 상태는 필수입니다.");
            eqpIds = List.copyOf(eqpIds);
        }
    }
}
