package com.nori.tc.ui.core.port.db;

import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.NewModel;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.model.UiModel;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/** 모델 변경안 원장과, 변경안을 적용하는 동안의 트랜잭션·잠금입니다. */
public interface ModelProposalPort {

    /** 어느 모델이든 그 action을 쓰는 Flow가 있으면 참입니다. 업무 서버처럼 대소문자를 구분하지 않습니다. */
    boolean actionUsed(String actionName);

    /** 이름이 같은 모델의 편집본입니다. 편집본이 없으면 최신 버전이고, 모델이 없으면 비어 있습니다. */
    Optional<UiModel> findCurrentVersion(String modelName);

    /** 이름과 버전이 모두 같은 버전입니다. 편집본도 찾습니다. */
    Optional<UiModel> findVersion(String modelName, String version);

    /** 편집본을 뺀 가장 최근 버전입니다. */
    Optional<UiModel> findLatestSavedVersion(String modelName);

    Optional<ModelProposal> find(UUID proposalId);

    Optional<ModelProposal> findByJob(String jobId, String changesDigest);

    /** 같은 작업의 같은 제안이 이미 있으면 새로 넣지 않고 그 제안을 돌려줍니다. */
    ModelProposal insert(ModelProposal proposal);

    /**
     * 적용을 한 트랜잭션에서 실행합니다. 다른 저장과 부딪히면 모두 되돌린 뒤 처음부터 다시 실행합니다.
     *
     * @throws com.nori.tc.ui.core.exception.UiConflictException 다른 저장이 끝나지 않아 적용하지 못했을 때
     */
    <T> T inApplyTransaction(Supplier<T> work);

    /** 원장 행을 잠그고 읽습니다. {@link #inApplyTransaction} 안에서만 부릅니다. */
    Optional<ModelProposal> lock(UUID proposalId);

    /**
     * 모델과 기준 버전, 그 버전에서 바꿀 종류의 행을 잠급니다. {@link #inApplyTransaction} 안에서만 부르고,
     * 잠그기 전에는 모델을 읽지 않습니다.
     */
    void lockModel(String modelName, long versionKey, Set<String> nodes);

    /**
     * 모델을 만들 때 필요한 AI 정책 잠금을 다른 잠금보다 먼저 얻습니다. {@link #inApplyTransaction} 안에서만 부릅니다.
     */
    void lockPolicy();

    /**
     * 만들 모델의 이름을 차지합니다. 공통 저장소는 같은 이름이 있으면 덮어쓰므로, 만들기 전에 이것으로 막습니다.
     * {@link #inApplyTransaction} 안에서만 부릅니다.
     *
     * @return 같은 이름의 모델이 이미 있거나, 새로 만들지 않는 루트가 없어졌거나 통신 방식이 다르면 거짓이며 아무것도 남기지 않습니다.
     */
    boolean claimNewModel(NewModel model, String branch, UiProtocolType commInterface, String user);

    /** 상태와 적용 기록을 저장합니다. {@link #inApplyTransaction} 안에서만 부릅니다. */
    void finish(ModelProposal proposal);
}
