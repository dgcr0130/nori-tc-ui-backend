package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.modelchange.ModelChange.Op;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.EditState;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.MatchedBy;
import com.nori.tc.ui.core.modelchange.ModelProposal.Status;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckoutBranchVersionCommand;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.DetailRowCommand;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelMessageFlow;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import tools.jackson.databind.ObjectMapper;

/**
 * AI가 만든 모델 변경안을 검사해 원장에 넣고, 제안한 사람이 누르면 편집본에 저장합니다.
 * 편집본 만들기와 상세 저장은 화면이 쓰는 포트를 그대로 부릅니다.
 */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class ModelProposalService {
    private static final Logger log = LoggerFactory.getLogger(ModelProposalService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LIFETIME = Duration.ofHours(24);
    private static final String EDIT_VERSION = "EDIT";
    private static final String STALE_MESSAGE = "변경안을 만든 뒤 모델이 바뀌어 적용하지 않았습니다. AI에게 다시 요청해 주세요.";

    private final ModelProposalPort proposals;
    private final ModelCrudPort models;
    private final ModelDetailQueryPort details;
    private final ModelDetailCommandPort detailCommands;
    private final ModelBranchCommandPort branches;
    private final EqpQueryPort equipment;
    private final UserPort users;

    public ModelProposalService(final ModelProposalPort proposals, final ModelCrudPort models, final ModelDetailQueryPort details,
                                final ModelDetailCommandPort detailCommands, final ModelBranchCommandPort branches,
                                final EqpQueryPort equipment, final UserPort users) {
        this.proposals = Objects.requireNonNull(proposals);
        this.models = Objects.requireNonNull(models);
        this.details = Objects.requireNonNull(details);
        this.detailCommands = Objects.requireNonNull(detailCommands);
        this.branches = Objects.requireNonNull(branches);
        this.equipment = Objects.requireNonNull(equipment);
        this.users = Objects.requireNonNull(users);
    }

    /** 모델 이름으로 찾고, 없으면 설비 ID로 찾아 그 설비에 연결된 모델을 읽습니다. 둘 다 없으면 비어 있습니다. */
    public Optional<ModelChangeContext> read(final String model, final long userPk) {
        return target(model, userId(userPk)).map(target -> new ModelChangeContext(target.version(), target.matchedBy(), target.state(),
                target.state() == EditState.OTHER ? editOwner(target.version()) : null,
                ModelTable.nodes(target.version().commInterface()),
                ModelContent.load(details, target.version().modelVersionKey()),
                equipment.findEqpIdsByModelVersionKey(target.version().modelVersionKey()).size()));
    }

    /** 모델은 바꾸지 않고 원장에만 저장합니다. 모델을 찾지 못하면 비어 있습니다. */
    public Optional<ModelProposalAnswer> propose(final String jobId, final long userPk, final String model, final String changesJson) {
        String userId = userId(userPk);
        return target(model, userId).map(target -> {
            var answer = propose(jobId, userPk, userId, target, changesJson);
            log.info("AI 모델 변경 제안. proposalId={}, modelVersionKey={}, changeCount={}, result={}",
                    answer.proposal() == null ? null : answer.proposal().id(), target.version().modelVersionKey(),
                    answer.proposal() == null ? 0 : answer.proposal().changes().size(),
                    answer.proposal() == null ? "REJECTED" : "CREATED");
            return answer;
        });
    }

    private ModelProposalAnswer propose(final String jobId, final long userPk, final String userId, final Target target,
                                        final String changesJson) {
        var version = target.version();
        var parsed = ModelChangeParser.parse(changesJson);
        if (!parsed.problems().isEmpty()) return new ModelProposalAnswer(null, parsed.problems());
        String digest = ModelContent.sha256(JSON.writeValueAsString(List.of(userPk, version.modelName(), parsed.changes())));
        var existing = proposals.findByJob(jobId, digest);
        if (existing.isPresent()) return new ModelProposalAnswer(existing.get(), List.of());
        String closed = closed(target);
        if (closed != null) return new ModelProposalAnswer(null, List.of(closed));

        var content = ModelContent.load(details, version.modelVersionKey());
        var problems = new ArrayList<String>();
        var preview = new ArrayList<ModelChangePreview>();
        for (var change : parsed.changes()) preview(change, version, content, problems).ifPresent(preview::add);
        if (!problems.isEmpty()) return new ModelProposalAnswer(null, problems);

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return new ModelProposalAnswer(proposals.insert(new ModelProposal(UUID.randomUUID(), jobId, digest, ModelProposal.EDIT_MODEL,
                userPk, userId, version.modelName(), version.commInterface(), version.modelVersionKey(), version.modelVersion(),
                edit(version), content.digest(), parsed.changes(), preview, warnings(parsed.changes(), version, content),
                Status.PENDING, now, now.plus(LIFETIME), null, null, null)), List.of());
    }

    /** 제안한 사람이 아니면 제안이 있다는 사실도 알리지 않습니다. */
    public ModelProposal find(final UUID proposalId, final long userPk) {
        return own(proposals.find(proposalId), userPk);
    }

    /** 편집본에 한 번만 저장합니다. 이미 적용했으면 그 기록을 돌려줍니다. */
    public ModelProposal apply(final UUID proposalId, final long userPk, final String userId) {
        var result = proposals.inApplyTransaction(() -> applyLocked(proposalId, userPk, userId));
        var proposal = result.proposal();
        log.info("AI 모델 변경 적용. proposalId={}, modelVersionKey={}, changeCount={}, result={}", proposalId,
                proposal.appliedVersionKey() == null ? proposal.baseVersionKey() : proposal.appliedVersionKey(),
                proposal.changes().size(), result.name());
        if (result.conflict() != null) throw new UiConflictException(result.conflict());
        return proposal;
    }

    private ApplyResult applyLocked(final UUID proposalId, final long userPk, final String userId) {
        var proposal = own(proposals.lock(proposalId), userPk);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        switch (proposal.statusAt(now)) {
            case APPLIED -> { return new ApplyResult(proposal, "ALREADY_APPLIED", null); }
            case STALE -> { return new ApplyResult(proposal, "STALE", STALE_MESSAGE); }
            case EXPIRED -> { return new ApplyResult(proposal, "EXPIRED", "변경안의 유효 시간이 지났습니다. AI에게 다시 요청해 주세요."); }
            case PENDING -> { }
        }
        var changes = proposal.changes().stream().collect(Collectors.groupingBy(ModelChange::node, LinkedHashMap::new, Collectors.toList()));
        long base = proposal.baseVersionKey();
        proposals.lockModel(proposal.modelName(), base, changes.keySet());
        // 잠근 뒤에 처음 읽어야 다른 저장이 끝난 내용을 봅니다.
        var version = proposals.findCurrentVersion(proposal.modelName()).orElse(null);
        if (version == null || version.modelVersionKey() != base || edit(version) != proposal.baseIsEdit()
                || version.status() == UiModelStatus.DEPRECATED || version.commInterface() != proposal.commInterface()) {
            return stale(proposal);
        }
        var content = ModelContent.load(details, base);
        if (!content.digest().equals(proposal.baseDigest())) return stale(proposal);

        // 편집본이 있으면 편집 중인 사람인지 확인하고, 없으면 새로 만듭니다.
        long target = branches.checkoutBranchVersion(new CheckoutBranchVersionCommand(base, userId)).modelVersionKey();
        var current = target == base ? content : ModelContent.load(details, target);
        changes.forEach((node, nodeChanges) -> detailCommands.saveDetailRows(target, node,
                merged(ModelTable.find(node), current, nodeChanges).stream().map(row -> new DetailRowCommand(null, row)).toList()));
        var applied = proposal.applied(now, userId, target);
        proposals.finish(applied);
        return new ApplyResult(applied, "APPLIED", null);
    }

    private ApplyResult stale(final ModelProposal proposal) {
        var stale = proposal.stale();
        proposals.finish(stale);
        return new ApplyResult(stale, "STALE", STALE_MESSAGE);
    }

    /** STALE 기록은 남겨야 하므로 충돌을 트랜잭션 안에서 던지지 않고 값으로 돌려줍니다. */
    private record ApplyResult(ModelProposal proposal, String name, String conflict) {}

    private record Target(UiModel version, MatchedBy matchedBy, EditState state) {}

    private Optional<Target> target(final String model, final String userId) {
        var named = proposals.findCurrentVersion(model);
        if (named.isPresent()) return named.map(version -> new Target(version, MatchedBy.MODEL_NAME, state(version, userId)));
        return equipment.findByEqpId(model)
                .flatMap(eqp -> models.findByModelVersionKey(eqp.modelVersionKey()))
                .flatMap(linked -> proposals.findCurrentVersion(linked.modelName()))
                .map(version -> new Target(version, MatchedBy.EQUIPMENT, state(version, userId)));
    }

    private static EditState state(final UiModel version, final String userId) {
        if (version.parentModel() == null || version.parentModel().isBlank()) return EditState.ROOT_ONLY;
        if (version.status() == UiModelStatus.DEPRECATED) return EditState.DEPRECATED;
        if (!edit(version)) return EditState.NONE;
        String owner = editOwner(version);
        return owner == null || owner.equals(userId.trim()) ? EditState.MINE : EditState.OTHER;
    }

    /** 체크아웃이 편집 중인 사람을 정하는 방식과 같습니다. */
    private static String editOwner(final UiModel version) {
        if (version.updatedBy() != null && !version.updatedBy().isBlank()) return version.updatedBy().trim();
        return version.createdBy() == null || version.createdBy().isBlank() ? null : version.createdBy().trim();
    }

    private static boolean edit(final UiModel version) {
        return EDIT_VERSION.equalsIgnoreCase(version.modelVersion());
    }

    /** 편집할 수 없는 모델이면 이유를 돌려줍니다. */
    private static String closed(final Target target) {
        return switch (target.state()) {
            case MINE, NONE -> null;
            case OTHER -> ModelChangeText.name(editOwner(target.version())) + "님이 편집 중인 모델이라 바꿀 수 없습니다.";
            case ROOT_ONLY -> "루트 모델은 바로 바꿀 수 없습니다. 브랜치를 만든 뒤 브랜치 이름으로 요청해 주세요.";
            case DEPRECATED -> "사용이 끝난(DEPRECATED) 모델이라 바꿀 수 없습니다. 새 브랜치를 만든 뒤 요청해 주세요.";
        };
    }

    /** 할 수 없는 변경이면 이유를 남기고 비어 있습니다. */
    private static Optional<ModelChangePreview> preview(final ModelChange change, final UiModel version, final ModelContent content,
                                                        final List<String> problems) {
        if (!ModelTable.nodes(version.commInterface()).contains(change.node())) {
            problems.add("이 모델의 통신 방식(" + version.commInterface() + ")에는 " + change.node() + " 종류가 없습니다.");
            return Optional.empty();
        }
        var table = ModelTable.find(change.node());
        var row = table.rows(content).stream().filter(cells -> change.name().equals(cells.getFirst())).findFirst();
        if (row.isPresent() == (change.op() == Op.ADD)) {
            problems.add(change.node() + "에 '" + ModelChangeText.name(change.name()) + "' 이름이 "
                    + (row.isPresent() ? "이미 있습니다." : "없습니다."));
            return Optional.empty();
        }
        var cells = new ArrayList<ModelChangePreview.Cell>();
        for (int index = 0; index < table.columns().size(); index++) {
            String column = table.columns().get(index);
            String before = row.isPresent() ? row.get().get(index + 1) : null;
            String after = change.cells().get(column);
            boolean shown = change.op() != Op.SET || change.cells().containsKey(column) && !Objects.equals(stored(before), after);
            if (shown) cells.add(new ModelChangePreview.Cell(column, before, after));
        }
        if (cells.isEmpty()) {
            problems.add(ModelChangeText.target(change.node(), change.name()) + " 값은 바뀌는 것이 없습니다.");
            return Optional.empty();
        }
        return Optional.of(new ModelChangePreview(change.op(), change.node(), change.name(), change.workflowName(), change.type(), cells));
    }

    /** 상세 저장이 값을 저장하는 모양입니다. */
    private static String stored(final String value) {
        return value == null || value.trim().isEmpty() ? null : value.trim();
    }

    /** 바꾸지 않는 행은 값과 순서를 그대로 두고, 새 행은 뒤에 붙입니다. */
    private static List<List<String>> merged(final ModelTable table, final ModelContent content, final List<ModelChange> changes) {
        Map<String, List<String>> rows = new LinkedHashMap<>();
        for (var row : table.rows(content)) rows.put(row.getFirst(), row);
        for (var change : changes) {
            if (rows.containsKey(change.name()) == (change.op() == Op.ADD)) {
                throw new IllegalStateException("검사한 모델과 저장할 모델의 행이 다릅니다. node=" + table.node());
            }
            if (change.op() == Op.REMOVE) {
                rows.remove(change.name());
                continue;
            }
            var row = rows.computeIfAbsent(change.name(), name -> {
                var added = new ArrayList<String>();
                added.add(name);
                table.columns().forEach(column -> added.add(null));
                return added;
            });
            change.cells().forEach((column, value) -> row.set(table.columns().indexOf(column) + 1, value));
        }
        return List.copyOf(rows.values());
    }

    private List<String> warnings(final List<ModelChange> changes, final UiModel version, final ModelContent content) {
        var warnings = new ArrayList<String>();
        if (edit(version)) {
            var used = equipment.findEqpIdsByModelVersionKey(version.modelVersionKey());
            if (!used.isEmpty()) {
                warnings.add("이 편집본을 쓰고 있는 개발 설비가 있습니다: " + ModelChangeText.names(used)
                        + ". 업무 서버가 이 모델을 다시 읽으면 바뀐 내용이 그 설비에 적용됩니다.");
            }
        }
        for (var change : changes) {
            var table = ModelTable.find(change.node());
            if (!table.message()) continue;
            var flows = content.flows().stream().filter(flow -> change.name().equals(flow.messageName()))
                    .map(UiModelMessageFlow::workflowName).toList();
            String message = ModelChangeText.target(change.node(), change.name());
            if (change.op() == Op.REMOVE && !flows.isEmpty()) {
                warnings.add("지우려는 " + message + " 메시지를 쓰는 Flow가 있습니다. 업무 " + ModelChangeText.names(flows)
                        + "의 Flow를 함께 확인해 주세요.");
            }
            if (change.op() == Op.ADD && table.communicationMessage() && flows.isEmpty()) {
                warnings.add("새 " + message + " 메시지를 처리하는 Flow가 없습니다. Flow를 만들기 전에는 이 메시지를 받아도 처리하지 않습니다.");
            }
        }
        return warnings;
    }

    private static ModelProposal own(final Optional<ModelProposal> proposal, final long userPk) {
        return proposal.filter(found -> found.proposerPk() == userPk)
                .orElseThrow(() -> new UiNotFoundException("변경안을 찾을 수 없습니다."));
    }

    private String userId(final long userPk) {
        return users.findByUserPk(userPk).orElseThrow(() -> new IllegalStateException("사용자를 찾을 수 없습니다. userPk=" + userPk)).userId();
    }
}
