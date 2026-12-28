package com.nori.tc.ui.adapter.db;

import com.nori.tc.db.core.model.store.TcModelStore;
import com.nori.tc.ui.adapter.db.mapper.UiModelDbMapper;
import com.nori.tc.ui.core.exception.UiConflictException;
import com.nori.tc.ui.core.modelchange.ModelChange;
import com.nori.tc.ui.core.modelchange.ModelChangePreview;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.NewModel;
import com.nori.tc.ui.core.port.db.ModelProposalPort;
import com.nori.tc.ui.domain.common.model.UiProtocolType;
import com.nori.tc.ui.domain.model.UiModel;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** 모델 변경안 원장입니다. */
@Repository
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class JdbcModelProposalPort implements ModelProposalPort {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final String DEADLOCK_DETECTED = "40P01";
    /** PostgreSQL이 교착을 찾기 시작하는 기본 1초보다 짧아야 화면 저장이 아니라 적용이 먼저 물러납니다. */
    private static final String LOCK_TIMEOUT = "300ms";
    private static final long RETRY_DELAY_MILLIS = 50;
    private static final Duration APPLY_LIMIT = Duration.ofSeconds(5);
    private static final Set<String> PLC_NODES = Set.of("plc-group", "plc-register");
    /** 모델 이름 하나로 지금의 버전을 고릅니다. 모델을 읽는 AI 도구의 판정({@link TcAiApprovalStore})도 이 질의를 씁니다. */
    static final String CURRENT_VERSION_KEY = """
            SELECT v.model_version_key
              FROM public.tc_model m JOIN public.tc_model_version v ON v.model_key = m.model_key
             WHERE m.model_name = ?
             ORDER BY upper(v.model_version) = 'EDIT' DESC, v.model_version_key DESC
             LIMIT 1
            """;
    private static final String COLUMNS = """
            SELECT proposal_id, job_id, changes_digest, kind, proposer_pk, proposer_id, model_name, comm_interface,
                   base_version_key, base_version, base_is_edit, base_digest, new_model, changes, preview, warnings, status,
                   created_at, expires_at, applied_at, applied_by, applied_version_key
              FROM public.tc_model_change_proposal
            """;

    private final JdbcTemplate jdbc;
    private final TcModelStore models;
    private final TransactionTemplate transaction;

    public JdbcModelProposalPort(final JdbcTemplate jdbc, final TcModelStore models, final PlatformTransactionManager manager) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.models = Objects.requireNonNull(models);
        this.transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Optional<UiModel> findCurrentVersion(final String modelName) {
        return jdbc.queryForList(CURRENT_VERSION_KEY, Long.class, modelName).stream().findFirst()
                .flatMap(models::findByModelVersionKey).map(UiModelDbMapper::toDomain);
    }

    @Override
    public Optional<UiModel> findVersion(final String modelName, final String version) {
        return models.findByNameVersion(modelName, version).map(UiModelDbMapper::toDomain);
    }

    @Override
    public Optional<UiModel> findLatestSavedVersion(final String modelName) {
        return jdbc.queryForList("""
                SELECT v.model_version_key
                  FROM public.tc_model m JOIN public.tc_model_version v ON v.model_key = m.model_key
                 WHERE m.model_name = ? AND upper(v.model_version) <> 'EDIT'
                 ORDER BY v.model_version_key DESC
                 LIMIT 1
                """, Long.class, modelName).stream().findFirst()
                .flatMap(models::findByModelVersionKey).map(UiModelDbMapper::toDomain);
    }

    @Override
    public Optional<ModelProposal> find(final UUID proposalId) {
        return jdbc.query(COLUMNS + " WHERE proposal_id = ?", JdbcModelProposalPort::proposal, proposalId).stream().findFirst();
    }

    @Override
    public Optional<ModelProposal> findByJob(final String jobId, final String changesDigest) {
        return jdbc.query(COLUMNS + " WHERE job_id = ? AND changes_digest = ?", JdbcModelProposalPort::proposal,
                jobId, changesDigest).stream().findFirst();
    }

    @Override
    public ModelProposal insert(final ModelProposal proposal) {
        jdbc.update("""
                INSERT INTO public.tc_model_change_proposal
                    (proposal_id, job_id, changes_digest, kind, proposer_pk, proposer_id, model_name, comm_interface,
                     base_version_key, base_version, base_is_edit, base_digest, new_model, changes, preview, warnings, status,
                     created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, ?, ?)
                ON CONFLICT (job_id, changes_digest) DO NOTHING
                """, proposal.id(), proposal.jobId(), proposal.changesDigest(), proposal.kind(), proposal.proposerPk(),
                proposal.proposerId(), proposal.modelName(), proposal.commInterface().name(), proposal.baseVersionKey(),
                proposal.baseVersion(), proposal.baseIsEdit(), proposal.baseDigest(),
                proposal.newModel() == null ? null : JSON.writeValueAsString(proposal.newModel()), JSON.writeValueAsString(proposal.changes()),
                JSON.writeValueAsString(proposal.preview()), JSON.writeValueAsString(proposal.warnings()),
                proposal.status().name(), sqlTime(proposal.createdAt()), sqlTime(proposal.expiresAt()));
        return findByJob(proposal.jobId(), proposal.changesDigest())
                .orElseThrow(() -> new IllegalStateException("모델 변경안을 저장하지 못했습니다. proposalId=" + proposal.id()));
    }

    @Override
    public <T> T inApplyTransaction(final Supplier<T> work) {
        Instant limit = Instant.now().plus(APPLY_LIMIT);
        while (true) {
            try {
                return transaction.execute(status -> {
                    jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, LOCK_TIMEOUT);
                    return work.get();
                });
            } catch (RuntimeException failure) {
                if (!blockedByOtherSave(failure)) throw failure;
                if (!Instant.now().isBefore(limit)) {
                    throw new UiConflictException("다른 저장이 진행 중이라 적용하지 못했습니다. 잠시 뒤 다시 적용해 주세요.", failure);
                }
                pause(failure);
            }
        }
    }

    private static boolean blockedByOtherSave(final Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql
                    && (LOCK_NOT_AVAILABLE.equals(sql.getSQLState()) || DEADLOCK_DETECTED.equals(sql.getSQLState()))) return true;
        }
        return false;
    }

    private static void pause(final RuntimeException failure) {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw failure;
        }
    }

    @Override
    public Optional<ModelProposal> lock(final UUID proposalId) {
        return jdbc.query(COLUMNS + " WHERE proposal_id = ? FOR UPDATE", JdbcModelProposalPort::proposal, proposalId)
                .stream().findFirst();
    }

    @Override
    public void lockModel(final String modelName, final long versionKey, final Set<String> nodes) {
        // 편집본을 만들거나 Flow를 바꾸면 트리거가 AI 정책을 배타로 잠급니다.
        boolean checkout = jdbc.queryForList("SELECT 1 FROM public.tc_model_version WHERE model_version_key = ? AND upper(model_version) = 'EDIT'",
                Integer.class, versionKey).isEmpty();
        if (checkout || nodes.contains("workflow")) lockPolicy();
        jdbc.queryForList("SELECT model_key FROM public.tc_model WHERE model_name = ? FOR UPDATE", Long.class, modelName);
        // 버전 행을 잠그면 다른 저장이 이 버전에 행을 더하지 못하고, 자식 행을 잠그면 지우지 못합니다.
        jdbc.queryForList("SELECT model_version_key FROM public.tc_model_version WHERE model_version_key = ? FOR UPDATE",
                Long.class, versionKey);
        for (String node : nodes) {
            if (PLC_NODES.contains(node)) continue;
            jdbc.queryForList("SELECT 1 FROM " + table(node) + " WHERE model_version_key = ? FOR UPDATE", Integer.class, versionKey);
        }
        if (nodes.stream().anyMatch(PLC_NODES::contains)) {
            // 그룹의 행을 잠그면 다른 저장이 레지스터를 더하지 못합니다.
            jdbc.queryForList("SELECT 1 FROM public.tc_model_plc_group WHERE model_version_key = ? FOR UPDATE", Integer.class, versionKey);
            jdbc.queryForList("""
                    SELECT 1 FROM public.tc_model_plc_register
                     WHERE group_key IN (SELECT group_key FROM public.tc_model_plc_group WHERE model_version_key = ?) FOR UPDATE
                    """, Integer.class, versionKey);
        }
        if (nodes.contains("workflow") || nodes.contains("dcop-itemes")) {
            jdbc.queryForList("SELECT 1 FROM public.tc_model_message_flow_dcop_item WHERE model_version_key = ? FOR UPDATE",
                    Integer.class, versionKey);
        }
    }

    @Override
    public void lockPolicy() {
        // 모델을 쥔 채 기다리지 않도록 행을 바꾸지 않는 문장으로 정책을 배타로 잠그는 트리거를 먼저 실행합니다.
        // tc_ai_lock_policy()는 공유 잠금이라 쓸 수 없습니다.
        jdbc.update("UPDATE public.tc_model_message_flow SET updated_at = updated_at WHERE false");
    }

    @Override
    public boolean claimNewModel(final NewModel model, final String branch, final UiProtocolType commInterface, final String user) {
        Optional<Long> root = Optional.empty();
        if (model.createsRoot()) {
            root = claim(model.root(), null, commInterface, user);
            if (root.isEmpty()) return false;
        } else if (jdbc.queryForList("""
                SELECT 1 FROM public.tc_model
                 WHERE model_name = ? AND parent_model IS NULL AND comm_interface = ? FOR KEY SHARE
                """, Integer.class, model.root(), commInterface.name()).isEmpty()) {
            return false;
        }
        if (claim(branch, model.root(), commInterface, user).isPresent()) return true;
        root.ifPresent(models::deleteByModelKey);
        return false;
    }

    /** 버전이 없는 행을 먼저 넣고 그 키를 돌려줍니다. 이어서 부르는 모델 생성이 이 행에 버전을 붙입니다. */
    private Optional<Long> claim(final String name, final String parent, final UiProtocolType commInterface, final String user) {
        return jdbc.queryForList("""
                INSERT INTO public.tc_model (model_name, parent_model, comm_interface, created_by, updated_by)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (model_name) DO NOTHING RETURNING model_key
                """, Long.class, name, parent, commInterface.name(), user, user).stream().findFirst();
    }

    @Override
    public boolean actionUsed(final String actionName) {
        return !jdbc.queryForList("SELECT 1 FROM public.tc_model_message_flow WHERE upper(trim(action_name)) = upper(?) LIMIT 1",
                Integer.class, actionName).isEmpty();
    }

    private static String table(final String node) {
        return switch (node) {
            case "model-parameter" -> "public.tc_model_param";
            case "secs-message" -> "public.tc_model_secs_message";
            case "socket-message" -> "public.tc_model_socket_message";
            case "mes-message" -> "public.tc_model_mes_message";
            case "variableides" -> "public.tc_model_variableid";
            case "reportides" -> "public.tc_model_reportid";
            case "eventides" -> "public.tc_model_eventid";
            case "workflow" -> "public.tc_model_message_flow";
            case "dcop-itemes" -> "public.tc_model_dcop_item";
            case "mdf" -> "public.tc_model_mdf";
            default -> throw new IllegalArgumentException("변경안으로 바꿀 수 없는 종류입니다. node=" + node);
        };
    }

    @Override
    public void finish(final ModelProposal proposal) {
        int updated = jdbc.update("""
                UPDATE public.tc_model_change_proposal
                   SET status = ?, applied_at = ?, applied_by = ?, applied_version_key = ?
                 WHERE proposal_id = ? AND status = 'PENDING'
                """, proposal.status().name(), proposal.appliedAt() == null ? null : sqlTime(proposal.appliedAt()),
                proposal.appliedBy(), proposal.appliedVersionKey(), proposal.id());
        if (updated != 1) throw new IllegalStateException("모델 변경안 상태를 저장하지 못했습니다. proposalId=" + proposal.id());
    }

    private static ModelProposal proposal(final ResultSet row, final int index) throws SQLException {
        return new ModelProposal(row.getObject("proposal_id", UUID.class), row.getString("job_id"), row.getString("changes_digest"),
                row.getString("kind"), row.getLong("proposer_pk"), row.getString("proposer_id"), row.getString("model_name"),
                UiProtocolType.valueOf(row.getString("comm_interface")), row.getObject("base_version_key", Long.class),
                row.getString("base_version"), row.getBoolean("base_is_edit"), row.getString("base_digest"),
                row.getString("new_model") == null ? null : JSON.readValue(row.getString("new_model"), NewModel.class),
                JSON.readValue(row.getString("changes"), new TypeReference<List<ModelChange>>() {}),
                JSON.readValue(row.getString("preview"), new TypeReference<List<ModelChangePreview>>() {}),
                JSON.readValue(row.getString("warnings"), new TypeReference<List<String>>() {}),
                ModelProposal.Status.valueOf(row.getString("status")), instant(row, "created_at"), instant(row, "expires_at"),
                instant(row, "applied_at"), row.getString("applied_by"), row.getObject("applied_version_key", Long.class));
    }

    private static Instant instant(final ResultSet row, final String column) throws SQLException {
        var time = row.getObject(column, OffsetDateTime.class);
        return time == null ? null : time.toInstant();
    }

    private static OffsetDateTime sqlTime(final Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
}
