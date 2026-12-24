package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;

/** 배포 이력을 읽는 경계입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다. */
public interface TcAiDeployPort {
    /** 전체 범위에서 배포 하나에 넣는 대상 항목의 최대 수입니다. 전체 대상 수는 {@link Deploy#totalTargets()}가 알립니다. */
    int MAX_TARGETS_PER_DEPLOY = 10;

    /**
     * 만든·시작한·끝난 시각 가운데 하나라도 기간에 들거나, 기간 전에 시작해 아직 끝나지 않은 배포입니다.
     * 기간은 시작을 포함하고 끝을 포함하지 않습니다. 최신 배포부터 배포 항목 하나와 그 대상 항목들이 이어집니다.
     *
     * @param eqpId 이 설비가 대상인 배포와 그 설비의 대상 항목만 읽습니다. null이면 모든 배포를 읽고
     *              대상은 실패한 것부터 {@link #MAX_TARGETS_PER_DEPLOY}개까지 넣습니다.
     */
    TcAiSourceResult<Entry> history(String eqpId, Instant from, Instant to, Instant deadline);

    /** 배포 또는 배포 대상 한 행입니다. */
    sealed interface Entry extends TcAiSourceItem permits Deploy, Target {}

    /** 원천에 없는 값은 null입니다. 대상 수는 설비 범위로 읽어도 배포 전체의 수입니다. */
    record Deploy(long deployKey, String deployName, String deployStatus, Instant createdAt, Instant startedAt,
                  Instant finishedAt, String modelName, String modelVersion, String businessJarName,
                  long totalTargets, long completedTargets, long failedTargets) implements Entry {
        public Deploy {
            Objects.requireNonNull(createdAt, "배포 생성 시각은 필수입니다.");
        }

        @Override public String ref() { return "deploy:" + deployKey; }
    }

    /** 원천에 없는 값은 null입니다. errorMessage는 가리지 않은 원문이며 투영이 가립니다. */
    record Target(long deployKey, long deployTargetKey, String deployName, Instant createdAt, String eqpId, String status,
                  String errorCode, String errorMessage) implements Entry {
        public Target {
            Objects.requireNonNull(createdAt, "배포 생성 시각은 필수입니다.");
        }

        @Override public String ref() { return "deploy:" + deployKey + ":" + deployTargetKey; }
    }
}
