package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.domain.common.model.UiProtocolType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 모델 변경안 원장의 한 행입니다.
 *
 * @param changesDigest 제안한 사람·모델·변경 내용의 지문이며, 같은 작업의 같은 제안을 찾는 데 씁니다.
 * @param modelName 바꿀 모델이며, 새 모델이면 만들 브랜치의 이름입니다.
 * @param baseVersionKey 바꾸거나 본뜰 버전이며, 빈 모델에서 시작하는 새 모델이면 null입니다. 버전 이름과 지문도 같습니다.
 * @param baseDigest 제안할 때 본 모델 내용의 지문
 * @param newModel {@link #NEW_MODEL}일 때만 있습니다.
 */
public record ModelProposal(UUID id, String jobId, String changesDigest, String kind, long proposerPk, String proposerId,
                            String modelName, UiProtocolType commInterface, Long baseVersionKey, String baseVersion,
                            boolean baseIsEdit, String baseDigest, NewModel newModel, List<ModelChange> changes,
                            List<ModelChangePreview> preview, List<String> warnings, Status status, Instant createdAt,
                            Instant expiresAt, Instant appliedAt, String appliedBy, Long appliedVersionKey) {
    public static final String EDIT_MODEL = "EDIT_MODEL";
    public static final String NEW_MODEL = "NEW_MODEL";

    /** 원장에는 EXPIRED를 저장하지 않습니다. */
    public enum Status { PENDING, APPLIED, STALE, EXPIRED }

    public ModelProposal {
        changes = List.copyOf(changes);
        preview = List.copyOf(preview);
        warnings = List.copyOf(warnings);
    }

    public Status statusAt(final Instant now) {
        return status == Status.PENDING && !now.isBefore(expiresAt) ? Status.EXPIRED : status;
    }

    ModelProposal stale() {
        return ended(Status.STALE, null, null, null);
    }

    ModelProposal applied(final Instant at, final String by, final long versionKey) {
        return ended(Status.APPLIED, at, by, versionKey);
    }

    private ModelProposal ended(final Status ended, final Instant at, final String by, final Long versionKey) {
        return new ModelProposal(id, jobId, changesDigest, kind, proposerPk, proposerId, modelName, commInterface,
                baseVersionKey, baseVersion, baseIsEdit, baseDigest, newModel, changes, preview, warnings, ended, createdAt,
                expiresAt, at, by, versionKey);
    }
}
