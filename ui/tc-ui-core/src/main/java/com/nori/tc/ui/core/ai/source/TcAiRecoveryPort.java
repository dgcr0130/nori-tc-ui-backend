package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;

/**
 * 지금 남아 있는 설비 격리와 복구 작업을 읽는 경계입니다. 범위는 설비 ID이거나 전체를 뜻하는 {@code ALL}이며,
 * 항목은 최신순입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다.
 */
public interface TcAiRecoveryPort {
    /** 형식이 잘못되어 읽지 못한 행을 뺐다는 사유입니다. */
    String MALFORMED_ROWS = "malformedRows";

    /** 격리는 만료되면 사라지므로 지금 격리돼 있는 설비만 나옵니다. */
    TcAiSourceResult<Quarantine> quarantines(String scope, Instant deadline);

    TcAiSourceResult<RepairTask> repairTasks(String scope, Instant deadline);

    /** 원천에 없는 값은 null입니다. reasonMessage는 가리지 않은 원문이며 투영이 가립니다. */
    record Quarantine(String ref, String eqpId, String reasonCode, String reasonMessage, Instant quarantinedAt)
            implements TcAiSourceItem {
        public Quarantine {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(eqpId, "격리된 설비는 필수입니다.");
            Objects.requireNonNull(quarantinedAt, "격리 시각은 필수입니다.");
        }
    }

    /** 원천에 없는 값은 null입니다. errorMessage는 가리지 않은 원문이며 투영이 가립니다. */
    record RepairTask(String ref, String taskId, String eqpId, String commandType, String repairAction,
                      String errorCode, String errorMessage, Instant createdAt) implements TcAiSourceItem {
        public RepairTask {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(taskId, "복구 작업 ID는 필수입니다.");
            Objects.requireNonNull(eqpId, "복구할 설비는 필수입니다.");
            Objects.requireNonNull(createdAt, "복구 작업 시각은 필수입니다.");
        }
    }
}
