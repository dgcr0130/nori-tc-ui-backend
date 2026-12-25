package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.ai.TcAiSecretNames;
import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.exception.UiNotFoundException;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.EditState;
import com.nori.tc.ui.core.modelchange.ModelChangeContext.MatchedBy;
import com.nori.tc.ui.core.modelchange.ModelProposal.Status;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CheckoutBranchVersionCommand;
import com.nori.tc.ui.core.port.db.ModelBranchCommandPort.CreateBranchModelCommand;
import com.nori.tc.ui.core.port.db.ModelCrudPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort;
import com.nori.tc.ui.core.port.db.ModelDetailCommandPort.DetailRowCommand;
import com.nori.tc.ui.core.port.db.ModelDetailQueryPort;
import com.nori.tc.ui.core.port.db.ModelFlowCommandPort;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort;
import com.nori.tc.ui.core.port.db.ModelRootCommandPort.CreateRootModelCommand;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.common.model.UiModelStatus;
import com.nori.tc.ui.domain.model.UiMessageFlow;
import com.nori.tc.ui.domain.model.UiModel;
import com.nori.tc.ui.domain.model.UiModelDcopItem;
import com.nori.tc.ui.domain.model.UiModelMdf;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import tools.jackson.databind.ObjectMapper;

/**
 * AI가 만든 모델 변경안을 검사해 원장에 넣고, 제안한 사람이 누르면 편집본에 저장합니다.
 * 모델과 편집본 만들기, 상세 저장은 화면이 쓰는 포트를 그대로 부릅니다.
 */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class ModelProposalService {
    private static final Logger log = LoggerFactory.getLogger(ModelProposalService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LIFETIME = Duration.ofHours(24);
    private static final String EDIT_VERSION = "EDIT";
    private static final String STALE_MESSAGE = "변경안을 만든 뒤 모델이 바뀌어 적용하지 않았습니다. AI에게 다시 요청해 주세요.";
    private static final String NEW_MODEL_STALE_MESSAGE =
            "변경안을 만든 뒤 같은 이름의 모델이 생겼거나 루트 또는 본뜰 모델이 바뀌어 적용하지 않았습니다. AI에게 다시 요청해 주세요.";
    /** AI 도구가 내보내는 목록은 100개까지입니다. */
    private static final int MAX_PLC_PROBLEMS = 50;
    private static final ModelContent EMPTY_MODEL = new ModelContent(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
            List.of(), List.of(), Map.of(), List.of(new UiModelMdf(0, 0, ModelRootCommandPort.DEFAULT_MDF_NAME,
                    ModelRootCommandPort.DEFAULT_MDF_XML.getBytes(StandardCharsets.UTF_8), null)), List.of(), List.of(), List.of());

    private final ModelProposalPort proposals;
    private final ModelCrudPort models;
    private final ModelDetailQueryPort details;
    private final ModelDetailCommandPort detailCommands;
    private final ModelFlowCommandPort flowCommands;
    private final ModelRootCommandPort roots;
    private final ModelBranchCommandPort branches;
    private final EqpQueryPort equipment;
    private final UserPort users;
    private final NewModelPlanner planner;

    public ModelProposalService(final ModelProposalPort proposals, final ModelCrudPort models, final ModelDetailQueryPort details,
                                final ModelDetailCommandPort detailCommands, final ModelFlowCommandPort flowCommands,
                                final ModelRootCommandPort roots, final ModelBranchCommandPort branches, final EqpQueryPort equipment,
                                final UserPort users) {
        this.proposals = Objects.requireNonNull(proposals);
        this.models = Objects.requireNonNull(models);
        this.details = Objects.requireNonNull(details);
        this.detailCommands = Objects.requireNonNull(detailCommands);
        this.flowCommands = Objects.requireNonNull(flowCommands);
        this.roots = Objects.requireNonNull(roots);
        this.branches = Objects.requireNonNull(branches);
        this.equipment = Objects.requireNonNull(equipment);
        this.users = Objects.requireNonNull(users);
        this.planner = new NewModelPlanner(proposals, models, equipment);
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
        var parsed = ModelChangeParser.parse(changesJson, version.commInterface());
        if (!parsed.problems().isEmpty()) return new ModelProposalAnswer(null, parsed.problems());
        String digest = ModelContent.sha256(JSON.writeValueAsString(List.of(userPk, version.modelName(), parsed.changes())));
        var existing = proposals.findByJob(jobId, digest);
        if (existing.isPresent()) return new ModelProposalAnswer(existing.get(), List.of());
        String closed = closed(target);
        if (closed != null) return new ModelProposalAnswer(null, List.of(closed));

        var content = ModelContent.load(details, version.modelVersionKey());
        var draft = ModelDraft.of(content, version.commInterface(), parsed.changes());
        var problems = problems(draft);
        if (!problems.isEmpty()) return new ModelProposalAnswer(null, problems);

        var warnings = equipmentWarning(draft, version);
        warnings.addAll(changeWarnings(draft));
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return new ModelProposalAnswer(proposals.insert(new ModelProposal(UUID.randomUUID(), jobId, digest, ModelProposal.EDIT_MODEL,
                userPk, userId, version.modelName(), version.commInterface(), version.modelVersionKey(), version.modelVersion(),
                edit(version), content.digest(), null, parsed.changes(), draft.preview(), sentences(warnings),
                Status.PENDING, now, now.plus(LIFETIME), null, null, null)), List.of());
    }

    /**
     * 새 모델을 만드는 변경안입니다. 모델은 만들지 않고 원장에만 저장합니다.
     *
     * @param equipmentReadable 설비 ID로 본뜰 모델을 찾아도 되면 참
     */
    public ModelProposalAnswer proposeNew(final String jobId, final long userPk, final String model, final String specJson,
                                          final boolean equipmentReadable) {
        ModelProposalAnswer answer;
        try {
            answer = proposeNew(jobId, userPk, userId(userPk).trim(), model, NewModelSpec.parse(specJson), equipmentReadable);
        } catch (NewModelSpec.Refused refused) {
            answer = new ModelProposalAnswer(null, List.of(ModelChangeText.sentence(refused.getMessage())));
        }
        log.info("AI 새 모델 제안. proposalId={}, changeCount={}, result={}", answer.proposal() == null ? null : answer.proposal().id(),
                answer.proposal() == null ? 0 : answer.proposal().changes().size(), answer.proposal() == null ? "REJECTED" : "CREATED");
        return answer;
    }

    private ModelProposalAnswer proposeNew(final String jobId, final long userPk, final String userId, final String model,
                                           final NewModelSpec spec, final boolean equipmentReadable) {
        String digest = ModelContent.sha256(JSON.writeValueAsString(List.of(ModelProposal.NEW_MODEL, userPk, model, spec)));
        var existing = proposals.findByJob(jobId, digest);
        if (existing.isPresent()) return new ModelProposalAnswer(existing.get(), List.of());

        var plan = planner.plan(model, spec, userId, equipmentReadable);
        var parsed = ModelChangeParser.parse(spec.changes(), plan.commInterface());
        if (!parsed.problems().isEmpty()) return new ModelProposalAnswer(null, parsed.problems());
        var source = plan.source();
        var content = source == null ? EMPTY_MODEL : ModelContent.load(details, source.modelVersionKey());
        var draft = ModelDraft.of(content, plan.commInterface(), parsed.changes());
        var problems = problems(draft);
        if (!problems.isEmpty()) return new ModelProposalAnswer(null, problems);

        var warnings = newModelWarnings(plan.model(), content);
        warnings.addAll(changeWarnings(draft));
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return new ModelProposalAnswer(proposals.insert(new ModelProposal(UUID.randomUUID(), jobId, digest, ModelProposal.NEW_MODEL,
                userPk, userId, plan.branch(), plan.commInterface(), source == null ? null : source.modelVersionKey(),
                source == null ? null : source.modelVersion(), source != null && edit(source), source == null ? null : content.digest(),
                plan.model(), parsed.changes(), draft.preview(), sentences(warnings),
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
            case STALE -> { return new ApplyResult(proposal, "STALE", staleMessage(proposal)); }
            case EXPIRED -> { return new ApplyResult(proposal, "EXPIRED", "변경안의 유효 시간이 지났습니다. AI에게 다시 요청해 주세요."); }
            case PENDING -> { }
        }
        var applied = (proposal.newModel() == null ? applyToEdit(proposal, userId) : createModel(proposal, userId))
                .map(target -> proposal.applied(now, userId, target)).orElseGet(proposal::stale);
        proposals.finish(applied);
        return applied.status() == Status.APPLIED ? new ApplyResult(applied, "APPLIED", null)
                : new ApplyResult(applied, "STALE", staleMessage(applied));
    }

    /** 저장한 편집본의 키이며, 제안한 뒤 모델이 바뀌었으면 비어 있습니다. */
    private Optional<Long> applyToEdit(final ModelProposal proposal, final String userId) {
        long base = proposal.baseVersionKey();
        proposals.lockModel(proposal.modelName(), base,
                proposal.changes().stream().map(ModelChange::node).collect(Collectors.toSet()));
        // 잠근 뒤에 처음 읽어야 다른 저장이 끝난 내용을 봅니다.
        var version = proposals.findCurrentVersion(proposal.modelName()).orElse(null);
        if (version == null || version.modelVersionKey() != base || edit(version) != proposal.baseIsEdit()
                || version.status() == UiModelStatus.DEPRECATED || version.commInterface() != proposal.commInterface()) {
            return Optional.empty();
        }
        var content = ModelContent.load(details, base);
        if (!content.digest().equals(proposal.baseDigest())) return Optional.empty();

        // 편집본이 있으면 편집 중인 사람인지 확인하고, 없으면 새로 만듭니다.
        long target = branches.checkoutBranchVersion(new CheckoutBranchVersionCommand(base, userId)).modelVersionKey();
        var current = target == base ? content : ModelContent.load(details, target);
        save(target, ModelDraft.of(current, version.commInterface(), proposal.changes()));
        return Optional.of(target);
    }

    /** 루트·브랜치·편집본을 만들고 변경을 저장한 편집본의 키이며, 이름을 쓸 수 없거나 본뜰 모델이 바뀌었으면 비어 있습니다. */
    private Optional<Long> createModel(final ModelProposal proposal, final String userId) {
        var model = proposal.newModel();
        Long base = proposal.baseVersionKey();
        proposals.lockPolicy();
        if (base != null) {
            proposals.lockModel(model.copyFrom(), base, Set.copyOf(ModelTable.nodes(proposal.commInterface())));
            var source = models.findByModelVersionKey(base).orElse(null);
            if (source == null || !source.modelName().equals(model.copyFrom()) || source.commInterface() != proposal.commInterface()
                    || !ModelContent.load(details, base).digest().equals(proposal.baseDigest())) return Optional.empty();
        }
        if (!proposals.claimNewModel(model, proposal.modelName(), proposal.commInterface(), userId)) return Optional.empty();
        long root = model.createsRoot()
                ? roots.createRootModel(new CreateRootModelCommand(model.root(), proposal.commInterface(), model.maker(), userId)).modelKey()
                : proposals.findCurrentVersion(model.root()).orElseThrow(() -> new IllegalStateException("루트 모델에 버전이 없습니다.")).modelKey();
        var branch = branches.createBranchModelFromAnyModel(new CreateBranchModelCommand(root, model.suffix(), base, userId));
        if (!branch.modelName().equals(proposal.modelName())) throw new IllegalStateException("제안한 이름과 만든 브랜치의 이름이 다릅니다.");
        long target = branches.checkoutBranchVersion(new CheckoutBranchVersionCommand(branch.modelVersionKey(), userId)).modelVersionKey();
        save(target, ModelDraft.of(ModelContent.load(details, target), proposal.commInterface(), proposal.changes()));
        return Optional.of(target);
    }

    /** 가리키는 쪽이 나중에 저장되도록 {@link ModelTable}의 순서로 저장합니다. */
    private void save(final long versionKey, final ModelDraft draft) {
        if (!draft.problems().isEmpty()) throw new IllegalStateException("검사한 모델과 저장할 모델이 다릅니다.");
        for (var table : ModelTable.values()) {
            if (!draft.changed(table)) continue;
            switch (table) {
                case FLOW -> saveFlows(versionKey, draft);
                case MDF -> detailCommands.replaceMdfFile(versionKey, draft.mdfName(), draft.mdfFile());
                default -> detailCommands.saveDetailRows(versionKey, table.node(), commands(table, draft.rows(table)));
            }
        }
    }

    private static List<DetailRowCommand> commands(final ModelTable table, final List<ModelRow> rows) {
        return rows.stream().map(row -> new DetailRowCommand(row.id() == null ? null : row.id().toString(), table.values(row))).toList();
    }

    /** 합친 모델을 저장할 수 없는 이유입니다. PLC 규칙은 상세 저장이 쓰는 검증으로 확인합니다. */
    private List<String> problems(final ModelDraft draft) {
        var problems = new ArrayList<>(draft.problems());
        var groups = draft.plcGroupsToCheck();
        if (groups.isEmpty()) return problems;
        var names = groups.stream().map(row -> row.key().name()).collect(Collectors.toSet());
        var registers = draft.rows(ModelTable.PLC_REGISTER).stream().filter(row -> names.contains(row.key().workflowName())).toList();
        var found = detailCommands.findPlcProblems(commands(ModelTable.PLC_GROUP, groups), commands(ModelTable.PLC_REGISTER, registers));
        found.stream().limit(MAX_PLC_PROBLEMS).map(problem -> problem.variableName() == null
                ? ModelChangeText.target(ModelTable.PLC_GROUP, new ModelRow.Key(null, null, problem.groupName())) + ": " + problem.reason()
                : ModelChangeText.target(ModelTable.PLC_REGISTER, new ModelRow.Key(problem.groupName(), null, problem.variableName()))
                        + ": " + problem.reason()).map(ModelChangeText::sentence).forEach(problems::add);
        if (found.size() > MAX_PLC_PROBLEMS) {
            problems.add("PLC 규칙에 어긋난 곳이 " + (found.size() - MAX_PLC_PROBLEMS) + "곳 더 있습니다.");
        }
        return problems;
    }

    /** 바꾸는 Flow만 저장합니다. 다른 Flow는 키와 DCOP 연결까지 그대로 둡니다. */
    private void saveFlows(final long versionKey, final ModelDraft draft) {
        Map<String, Long> dcopKeys = details.findDcopItemsByModelVersionKey(versionKey).stream()
                .collect(Collectors.toMap(UiModelDcopItem::dcopItemName, UiModelDcopItem::dcopItemKey));
        for (var change : draft.applied()) {
            if (change.table() != ModelTable.FLOW) continue;
            if (change.after() == null) {
                flowCommands.deleteFlow(versionKey, change.before().id());
                continue;
            }
            var row = change.after();
            long flowKey = change.before() != null ? change.before().id()
                    : flowCommands.insertFlow(versionKey, row.key().workflowName(), row.key().name());
            // 적지 않은 연결은 null로 넘겨 건드리지 않습니다.
            List<Long> connected = change.before() != null && !change.change().cells().containsKey("dcopItems") ? null
                    : ModelColumn.names(row.cell("dcopItems")).stream().map(dcopKeys::get).toList();
            flowCommands.updateFlow(versionKey, flowKey, new UiMessageFlow(flowKey, row.key().workflowName(), row.key().name(),
                    row.cell("eventId"), row.cell("transactionId"), row.cell("workflowFilter"), row.cell("actionName"),
                    row.cell("actionDataIndex"), null, connected));
        }
    }

    private static String staleMessage(final ModelProposal proposal) {
        return proposal.newModel() == null ? STALE_MESSAGE : NEW_MODEL_STALE_MESSAGE;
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
    static String editOwner(final UiModel version) {
        if (version.updatedBy() != null && !version.updatedBy().isBlank()) return version.updatedBy().trim();
        return version.createdBy() == null || version.createdBy().isBlank() ? null : version.createdBy().trim();
    }

    static boolean edit(final UiModel version) {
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

    private List<String> equipmentWarning(final ModelDraft draft, final UiModel version) {
        var warnings = new ArrayList<String>();
        if (edit(version)) {
            var used = equipment.findEqpIdsByModelVersionKey(version.modelVersionKey());
            if (!used.isEmpty()) {
                // 업무 서버는 DCOP 항목과 그 연결을 메시지를 처리할 때마다 DB에서 읽습니다.
                boolean immediate = draft.applied().stream().anyMatch(change -> change.table() == ModelTable.DCOP
                        || change.table() == ModelTable.FLOW && change.sets("dcopItems"));
                warnings.add("이 편집본을 쓰고 있는 개발 설비가 있습니다: " + ModelChangeText.names(used)
                        + ". 업무 서버가 이 모델을 다시 읽으면 바뀐 내용이 그 설비에 적용됩니다."
                        + (immediate ? " DCOP 변경은 저장하면 바로 적용됩니다." : ""));
            }
        }
        return warnings;
    }

    private static List<String> newModelWarnings(final NewModel model, final ModelContent source) {
        var warnings = new ArrayList<String>();
        if (model.createsRoot()) {
            warnings.add("새 루트 '" + ModelChangeText.name(model.root())
                    + "'에는 내용이 빈 운영(OPERATE) 버전이 생기고, 운영 설비의 모델 선택 목록에 이 루트가 나옵니다.");
        }
        var secrets = source.parameters().stream().filter(row -> TcAiSecretNames.contains(row.paramName())
                && row.paramValue() != null && !row.paramValue().isBlank()).map(row -> row.paramName()).distinct().toList();
        if (!secrets.isEmpty()) {
            warnings.add("본뜨는 모델의 비밀 파라미터 값도 새 모델에 함께 복사됩니다: " + ModelChangeText.names(secrets) + ".");
        }
        return warnings;
    }

    private List<String> changeWarnings(final ModelDraft draft) {
        var warnings = new ArrayList<>(draft.warnings());
        draft.applied().stream().filter(change -> change.table() == ModelTable.FLOW && change.sets("actionName"))
                .map(change -> change.after().cell("actionName")).distinct().filter(action -> !proposals.actionUsed(action))
                .forEach(action -> warnings.add("action 이름 '" + ModelChangeText.name(action)
                        + "'은(는) 어느 모델의 Flow에서도 쓴 적이 없습니다. 업무 서버에 있는 이름인지 확인해 주세요."));
        return warnings;
    }

    private static List<String> sentences(final List<String> texts) {
        return texts.stream().map(ModelChangeText::sentence).toList();
    }

    private static ModelProposal own(final Optional<ModelProposal> proposal, final long userPk) {
        return proposal.filter(found -> found.proposerPk() == userPk)
                .orElseThrow(() -> new UiNotFoundException("변경안을 찾을 수 없습니다."));
    }

    private String userId(final long userPk) {
        return users.findByUserPk(userPk).orElseThrow(() -> new IllegalStateException("사용자를 찾을 수 없습니다. userPk=" + userPk)).userId();
    }
}
