package com.nori.tc.ui.adapters.web.dto.response;

import com.nori.tc.ui.core.modelchange.ModelChangePreview;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import java.time.Instant;
import java.util.List;

/**
 * AI가 만든 모델 변경안입니다. 시각은 모두 UTC ISO-8601 글자입니다.
 *
 * @param status PENDING, APPLIED, STALE, EXPIRED 가운데 하나
 * @param appliedVersionKey 변경을 저장한 편집본의 키이며, 적용하기 전에는 null입니다.
 * @param newModel 새로 만들 모델이며, 있는 모델을 바꾸는 변경안이면 null입니다.
 */
public record ModelProposalResponse(String proposalId, String kind, String status, Model model, List<ModelChangePreview> changes,
                                    List<String> warnings, String createdAt, String expiresAt, String appliedAt, String appliedBy,
                                    Long appliedVersionKey, NewModel newModel) {
    private static final String EDIT_VERSION = "EDIT";

    /**
     * @param version 변경안의 기준 버전 이름이며, 새 모델이면 변경을 저장할 편집본입니다.
     * @param createsEdit 적용할 때 편집본을 새로 만들면 참
     */
    public record Model(String name, String version, String commInterface, boolean createsEdit) {}

    /** @param copyFrom 본뜨는 모델의 이름이며, 빈 모델에서 시작하면 {@code copyVersion}과 함께 null입니다. */
    public record NewModel(String root, boolean createsRoot, String branch, String commInterface, String maker, String copyFrom,
                           String copyVersion) {}

    public static ModelProposalResponse from(final ModelProposal proposal, final Instant now) {
        var created = proposal.newModel();
        String commInterface = proposal.commInterface().name();
        return new ModelProposalResponse(proposal.id().toString(), proposal.kind(), proposal.statusAt(now).name(),
                new Model(proposal.modelName(), created == null ? proposal.baseVersion() : EDIT_VERSION, commInterface,
                        created != null || !proposal.baseIsEdit()),
                proposal.preview(), proposal.warnings(), proposal.createdAt().toString(), proposal.expiresAt().toString(),
                proposal.appliedAt() == null ? null : proposal.appliedAt().toString(), proposal.appliedBy(), proposal.appliedVersionKey(),
                created == null ? null : new NewModel(created.root(), created.createsRoot(), proposal.modelName(), commInterface,
                        created.maker(), created.copyFrom(), created.copyVersion()));
    }
}
