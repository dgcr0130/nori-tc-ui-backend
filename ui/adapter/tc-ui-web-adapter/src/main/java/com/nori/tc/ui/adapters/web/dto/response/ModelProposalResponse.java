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
 */
public record ModelProposalResponse(String proposalId, String kind, String status, Model model, List<ModelChangePreview> changes,
                                    List<String> warnings, String createdAt, String expiresAt, String appliedAt, String appliedBy,
                                    Long appliedVersionKey) {

    /**
     * @param version 변경안의 기준 버전 이름
     * @param createsEdit 적용할 때 편집본을 새로 만들면 참
     */
    public record Model(String name, String version, String commInterface, boolean createsEdit) {}

    public static ModelProposalResponse from(final ModelProposal proposal, final Instant now) {
        return new ModelProposalResponse(proposal.id().toString(), proposal.kind(), proposal.statusAt(now).name(),
                new Model(proposal.modelName(), proposal.baseVersion(), proposal.commInterface().name(), !proposal.baseIsEdit()),
                proposal.preview(), proposal.warnings(), proposal.createdAt().toString(), proposal.expiresAt().toString(),
                proposal.appliedAt() == null ? null : proposal.appliedAt().toString(), proposal.appliedBy(), proposal.appliedVersionKey());
    }
}
