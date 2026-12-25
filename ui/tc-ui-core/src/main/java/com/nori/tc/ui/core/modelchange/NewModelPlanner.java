package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.NewModelSpec.Refused;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.model.UiModel;

/** 새 모델 요청을 지금 있는 모델과 대조해 만들 이름과 본뜰 버전을 정합니다. 아무것도 저장하지 않습니다. */
final class NewModelPlanner {
    private static final int MAX_NAME_LENGTH = 1000;

    /** @param source 본뜰 버전이며, 빈 모델에서 시작하면 null입니다. */
    record Plan(NewModel model, String branch, UiProtocolType commInterface, UiModel source) {}

    private final ModelProposalPort proposals;
    private final ModelCrudPort models;
    private final EqpQueryPort equipment;

    NewModelPlanner(final ModelProposalPort proposals, final ModelCrudPort models, final EqpQueryPort equipment) {
        this.proposals = proposals;
        this.models = models;
        this.equipment = equipment;
    }

    /**
     * @param equipmentReadable 설비 ID로 본뜰 모델을 찾아도 되면 참
     * @throws Refused 만들 수 없는 요청일 때
     */
    Plan plan(final String name, final NewModelSpec spec, final String userId, final boolean equipmentReadable) {
        String root = name.trim();
        NewModelSpec.checkCharacters("모델 이름", root);
        var existing = proposals.findCurrentVersion(root).orElse(null);
        if (existing != null && existing.parentModel() != null && !existing.parentModel().isBlank()) {
            throw new Refused("'" + ModelChangeText.name(root) + "'은(는) 브랜치입니다. 브랜치 아래에는 만들 수 없습니다. 루트 이름으로 요청해 주세요.");
        }
        if (existing != null && spec.maker() != null) {
            throw new Refused("이미 있는 루트의 제조사는 바꿀 수 없습니다. maker를 null로 적어 주세요.");
        }
        var source = source(existing, spec, userId, equipmentReadable);
        var commInterface = commInterface(existing, spec, source);
        String suffix = spec.suffix() == null ? freeSuffix(root, userId) : spec.suffix();
        String branch = branch(root, suffix, userId);
        if (branch.length() > MAX_NAME_LENGTH) {
            throw new Refused("새 브랜치의 이름이 너무 깁니다. " + MAX_NAME_LENGTH + "자까지 쓸 수 있습니다.");
        }
        if (proposals.findCurrentVersion(branch).isPresent()) {
            throw new Refused("'" + ModelChangeText.name(branch) + "' 모델이 이미 있습니다. 다른 suffix를 적어 주세요.");
        }
        return new Plan(new NewModel(root, existing == null, suffix, spec.maker(), source == null ? null : source.modelName(),
                source == null ? null : source.modelVersion()), branch, commInterface, source);
    }

    private UiModel source(final UiModel root, final NewModelSpec spec, final String userId, final boolean equipmentReadable) {
        if (spec.copyFrom() == null && root == null) {
            if (spec.copyVersion() != null) throw new Refused("본뜰 모델(copyFrom) 없이 버전(copyVersion)만 적을 수 없습니다.");
            return null;
        }
        String name = spec.copyFrom() == null ? root.modelName() : sourceName(spec.copyFrom(), equipmentReadable);
        if (spec.copyVersion() == null) {
            return proposals.findLatestSavedVersion(name).orElseThrow(() -> new Refused("본뜰 모델 '" + ModelChangeText.name(name)
                    + "'에 저장한 버전이 없습니다. 편집본을 본뜨려면 copyVersion에 EDIT를 적어 주세요."));
        }
        var version = proposals.findVersion(name, spec.copyVersion()).orElseThrow(() -> new Refused("본뜰 모델 '" + ModelChangeText.name(name)
                + "'에 '" + ModelChangeText.name(spec.copyVersion()) + "' 버전이 없습니다."));
        String owner = ModelProposalService.editOwner(version);
        if (ModelProposalService.edit(version) && owner != null && !owner.equals(userId)) {
            throw new Refused(ModelChangeText.name(owner) + "님이 편집 중인 버전은 본뜰 수 없습니다. 저장한 버전을 골라 주세요.");
        }
        return version;
    }

    /** 모델 이름으로 먼저 찾고, 없으면 설비 ID로 찾아 그 설비에 연결된 모델을 고릅니다. */
    private String sourceName(final String copyFrom, final boolean equipmentReadable) {
        var named = proposals.findCurrentVersion(copyFrom);
        if (named.isPresent()) return named.get().modelName();
        String missing = "본뜰 모델 '" + ModelChangeText.name(copyFrom) + "'을(를) 찾을 수 없습니다.";
        // 권한이 없으면 그런 설비가 있는지도 알리지 않습니다.
        if (!equipmentReadable) throw new Refused(missing + " 설비 ID라면 설비 조회 권한이 있어야 합니다.");
        return equipment.findByEqpId(copyFrom).flatMap(eqp -> models.findByModelVersionKey(eqp.modelVersionKey()))
                .map(UiModel::modelName).orElseThrow(() -> new Refused(missing));
    }

    private static UiProtocolType commInterface(final UiModel root, final NewModelSpec spec, final UiModel source) {
        var decided = root != null ? root.commInterface() : spec.commInterface() != null ? spec.commInterface()
                : source != null ? source.commInterface() : null;
        if (decided == null) throw new Refused("새 모델의 통신 방식(commInterface)을 SECS, SOCKET, PLC 가운데 하나로 적어 주세요.");
        if (spec.commInterface() != null && spec.commInterface() != decided) {
            throw new Refused("루트 모델의 통신 방식은 " + decided + "입니다. 다른 통신 방식(" + spec.commInterface() + ")의 브랜치는 만들 수 없습니다.");
        }
        if (source != null && source.commInterface() != decided) {
            throw new Refused("통신 방식이 다른 모델은 본뜰 수 없습니다. 만들 모델은 " + decided + ", 본뜰 모델은 " + source.commInterface() + "입니다.");
        }
        return decided;
    }

    private String freeSuffix(final String root, final String userId) {
        for (int number = 1; ; number++) {
            String suffix = "T%02d".formatted(number);
            if (proposals.findCurrentVersion(branch(root, suffix, userId)).isEmpty()) return suffix;
        }
    }

    /** 브랜치를 만드는 코드가 붙이는 이름입니다. 적용할 때 만든 이름과 같은지 다시 확인합니다. */
    private static String branch(final String root, final String suffix, final String userId) {
        return root + "_" + suffix + "_" + userId;
    }
}
