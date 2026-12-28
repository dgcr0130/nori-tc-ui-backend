package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiDocumentScope;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.TcAiPublicTool.ResourceKind;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import static com.nori.tc.ui.core.port.db.TcAiApprovalPort.flowRow;
import static com.nori.tc.ui.core.port.db.TcAiApprovalPort.modelRow;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public final class TcAiApprovalStore implements TcAiApprovalPort {
    private static final String EQUIPMENT_PERMISSION = "EQP_READ";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final UserPort users;
    private final PermissionPort permissions;
    private final ObjectMapper json;

    public TcAiApprovalStore(JdbcTemplate jdbc, PlatformTransactionManager manager, UserPort users,
                             PermissionPort permissions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.users = users;
        this.permissions = permissions;
        this.json = json;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public Decision approveSend(Boundary boundary) {
        if (!Set.of("QUERY_SEND", "MODEL_SEND").contains(boundary.purpose()) || boundary.inputDigest() == null) {
            throw new IllegalArgumentException("송신 승인 목적과 지문이 필요합니다.");
        }
        return Objects.requireNonNull(transaction.execute(status -> {
            long revision = lockPolicy(boundary.expiresAt());
            var evaluation = new Evaluation(boundary.subject());
            var verdicts = evaluation.verdicts(boundary.scopes());
            Long version = null;
            if (boundary.purpose().equals("QUERY_SEND")) {
                var first = boundary.scopes().getFirst();
                if (modelBound(first.toolId())) version = evaluation.boundVersion(first.resourceId());
                else if (modelNamed(first.toolId())) version = evaluation.equipmentModel(first.resourceId());
                // 소비할 업무 도구의 자원 범위만 질의 승인의 첫 범위가 될 수 있습니다.
                boolean consumable = first.rowId() == null && TcAiPublicTool.find(first.toolId()) != null
                        && (!modelBound(first.toolId()) || version != null);
                if (!consumable) verdicts.set(0, Verdict.DENY);
            }
            UUID id = UUID.randomUUID();
            if (verdicts.stream().anyMatch(verdict -> verdict != Verdict.ALLOW)) return new Decision(verdicts, revision, id);
            int inserted = jdbc.update("""
                    INSERT INTO public.tc_ai_send_approval
                        (decision_id, system_id, subject, job_id, purpose, boundary_id, attempt,
                         expires_at, policy_revision, scopes, input_digest, permission_digest, resource_model_version)
                    SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?
                    WHERE clock_timestamp() < ?
                    ON CONFLICT (system_id, job_id, purpose, boundary_id, attempt) DO NOTHING
                    """, id, boundary.systemId(), boundary.subject(), boundary.jobId(), boundary.purpose(),
                    boundary.boundaryId(), boundary.attempt(), sqlTime(boundary.expiresAt()),
                    revision, json.writeValueAsString(boundary.scopes()), boundary.inputDigest(), boundary.permissionDigest(),
                    version, sqlTime(boundary.expiresAt()));
            if (inserted != 1) {
                throw new IllegalStateException("송신 승인 원장을 기록하지 못했습니다. 같은 경계가 이미 있거나 기한이 지났습니다. job="
                        + boundary.jobId() + " boundary=" + boundary.boundaryId() + " attempt=" + boundary.attempt());
            }
            return new Decision(verdicts, revision, id);
        }));
    }

    @Override
    public Decision checkCurrent(Boundary boundary) {
        return Objects.requireNonNull(transaction.execute(status -> {
            long revision = lockPolicy(boundary.expiresAt());
            return new Decision(new Evaluation(boundary.subject()).verdicts(boundary.scopes()), revision, UUID.randomUUID());
        }));
    }

    @Override
    public boolean consumeQuery(QueryUse use) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            // 소비는 정확히 한 번이며 현재 설비가 승인 시점과 같은 모델에 연결되어야 합니다.
            // 모델 이름으로 읽는 질의는 그 이름의 지금 버전이 승인 시점과 같아야 합니다.
            lockPolicy(use.expiresAt());
            return jdbc.update("""
                    INSERT INTO public.tc_ai_query_consumption (decision_id)
                    SELECT a.decision_id FROM public.tc_ai_send_approval a
                    WHERE a.decision_id = ? AND a.system_id = ? AND a.subject = ? AND a.job_id = ?
                      AND a.permission_digest = ? AND a.input_digest = ? AND a.purpose = 'QUERY_SEND'
                      AND a.scopes->0->>'contractDigest' = ?
                      AND a.scopes->0->>'toolId' = ? AND a.scopes->0->>'resourceId' = ?
                      AND (a.resource_model_version IS NULL OR EXISTS (
                          SELECT 1 FROM public.tc_eqp e
                           WHERE e.eqp_id = ? AND e.model_version_key = a.resource_model_version)
                           OR (? AND NOT EXISTS (SELECT 1 FROM public.tc_eqp e WHERE e.eqp_id = ?)
                               AND a.resource_model_version = (%s)))
                      AND clock_timestamp() < a.expires_at
                    ON CONFLICT DO NOTHING
                    """.formatted(JdbcModelProposalPort.CURRENT_VERSION_KEY), use.decisionId(), use.systemId(), use.subject(), use.jobId(),
                    use.permissionDigest(), use.inputDigest(), use.contractDigest(), use.toolId(), use.resourceId(),
                    use.resourceId(), modelBound(use.toolId()), use.resourceId(), use.resourceId()) == 1;
        }));
    }

    @Override
    public <T> T readFlows(String subject, Set<String> ceiling, String resource, Instant expiresAt,
                           Function<FlowAccess, T> read, T denied) {
        return transaction.execute(status -> {
            lockPolicy(expiresAt);
            var evaluation = new Evaluation(subject);
            var policy = evaluation.policy;
            if (!policy.active() || !ceiling.containsAll(FLOW_PERMISSIONS) || !policy.codes().containsAll(FLOW_PERMISSIONS)) {
                return denied;
            }
            Long version = evaluation.boundVersion(resource);
            if (version == null || !live(expiresAt)) return denied;
            var visible = new HashSet<>(FLOW_FIELDS);
            visible.removeAll(policy.blocked(FLOW_TOOL));
            var flows = new LinkedHashMap<Long, Set<String>>();
            if (!visible.isEmpty()) {
                for (long id : jdbc.queryForList("""
                        SELECT message_flow_key FROM public.tc_model_message_flow
                        WHERE model_version_key = ? ORDER BY message_flow_key
                        """, Long.class, version)) flows.put(id, visible);
            }
            T result = read.apply(new FlowAccess(version, flows));
            return live(expiresAt) ? result : denied;
        });
    }

    @Override
    public <T> T readPublic(String subject, Set<String> ceiling, TcAiPublicTool tool, String resource,
                            Instant expiresAt, Function<PublicAccess, T> read, T denied) {
        return Objects.requireNonNull(transaction.execute(status -> {
            lockPolicy(expiresAt);
            var evaluation = new Evaluation(subject);
            var policy = evaluation.policy;
            if (!policy.active() || !ceiling.containsAll(tool.permissions()) || !policy.codes().containsAll(tool.permissions())) {
                return denied;
            }
            if (!evaluation.resourceAllowed(tool, resource, ceiling)) return denied;
            Long version = tool.resourceKind() == ResourceKind.MODEL_BOUND ? evaluation.boundVersion(resource) : null;
            var visible = new HashSet<>(tool.fields());
            visible.removeAll(policy.blocked(tool.id()));
            T result = read.apply(new PublicAccess(visible, policy.codes(), version));
            return live(expiresAt) ? result : denied;
        }));
    }

    private static boolean modelBound(String toolId) {
        var tool = TcAiPublicTool.find(toolId);
        return tool != null && tool.resourceKind() == ResourceKind.MODEL_BOUND;
    }

    private static boolean modelNamed(String toolId) {
        var tool = TcAiPublicTool.find(toolId);
        return tool != null && tool.resourceKind() == ResourceKind.MODEL_NAME;
    }

    /** 한 판정(한 트랜잭션·공유 정책 잠금) 안에서만 쓰는 적재 결과입니다. 판정 간 공유하지 않습니다. */
    private final class Evaluation {
        private final String subject;
        private final Policy policy;
        private final Map<String, Equipment> equipment = new HashMap<>();
        private final Map<String, Boolean> lines = new HashMap<>();
        private final Map<String, Boolean> models = new HashMap<>();
        private final Map<String, Optional<Long>> currentVersions = new HashMap<>();
        private final Map<List<Long>, Boolean> flows = new HashMap<>();

        private Evaluation(String subject) {
            this.subject = subject;
            this.policy = policy(subject);
        }

        private List<Verdict> verdicts(List<Scope> scopes) {
            var verdicts = new ArrayList<Verdict>(scopes.size());
            for (Scope scope : scopes) verdicts.add(allowed(scope) ? Verdict.ALLOW : Verdict.DENY);
            return verdicts;
        }

        private boolean allowed(Scope scope) {
            if (!policy.active() || !policy.codes().containsAll(scope.requiredPermissions())) return false;
            var document = TcAiDocumentScope.find(scope.toolId());
            if (document != null) {
                return scope.rowId() == null && scope.fieldId() == null && document.resource().equals(scope.resourceId());
            }
            var tool = TcAiPublicTool.find(scope.toolId());
            if (tool == null) return false;
            if (scope.fieldId() != null && (!tool.fields().contains(scope.fieldId())
                    || policy.blocked(tool.id()).contains(scope.fieldId()))) return false;
            if (!resourceAllowed(tool, scope.resourceId(), policy.codes())) return false;
            return switch (tool) {
                case SELF -> scope.rowId() == null || scope.rowId().equals(scope.resourceId());
                case FLOWS -> flowAllowed(scope);
                case MODEL -> scope.rowId() == null || modelRow(boundVersion(scope.resourceId()), scope.rowId());
                default -> true;
            };
        }

        /** 범위 판정과 공개 조회가 함께 쓰는 자원 종류별 판정입니다. {@code ceiling}은 요청에 위임된 권한입니다. */
        private boolean resourceAllowed(TcAiPublicTool tool, String resource, Set<String> ceiling) {
            ResourceKind kind = tool.resourceKind();
            return kind.wellFormed(resource) && switch (kind) {
                case ACTOR -> resource.equals("actor:" + subject);
                case EQUIPMENT -> equipment(resource).exists();
                case MODEL_BOUND -> boundVersion(resource) != null;
                case LINE_SCOPE -> resource.equals(TcAiPublicTool.ALL) || lineExists(resource);
                case EQUIPMENT_SCOPE -> resource.equals(TcAiPublicTool.ALL) || equipment(resource).exists();
                // 새 모델 이름은 아직 없는 이름일 수 있어 만들 수 있는지는 도구가 판단합니다.
                case SERVICE, TRACE, SYMBOL, FILE, NEW_MODEL_NAME -> true;
                // 설비로 찾은 모델은 그 설비를 볼 수 있어야 합니다.
                case MODEL_NAME -> modelExists(resource) || equipmentModel(resource) != null
                        && ceiling.contains(EQUIPMENT_PERMISSION) && policy.codes().contains(EQUIPMENT_PERMISSION);
            };
        }

        /**
         * 모델에 묶인 자원이 지금 가리키는 모델 버전이며, 없으면 null입니다. 설비가 먼저이고, 그 이름의 설비가 없을 때만 모델 이름으로 봅니다.
         * 모델 이름으로 볼 때는 모델을 고치는 도구와 같은 이름 형식과 같은 버전(편집본, 없으면 최신)을 씁니다.
         */
        private Long boundVersion(String resource) {
            var equipment = equipment(resource);
            if (equipment.exists() || !ResourceKind.MODEL_NAME.wellFormed(resource)) return equipment.version();
            return currentVersions.computeIfAbsent(resource, name -> jdbc.queryForList(JdbcModelProposalPort.CURRENT_VERSION_KEY,
                    Long.class, name).stream().findFirst()).orElse(null);
        }

        /** 버전이 하나도 없는 모델은 바꿀 기준이 없으므로 없는 것으로 봅니다. */
        private boolean modelExists(String modelName) {
            return models.computeIfAbsent(modelName, name -> Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM public.tc_model m JOIN public.tc_model_version v ON v.model_key = m.model_key
                                   WHERE m.model_name = ?)
                    """, Boolean.class, name)));
        }

        /** 모델 이름이 아니라 설비 ID일 때 그 설비에 연결된 모델 버전입니다. */
        private Long equipmentModel(String resource) {
            return modelExists(resource) ? null : equipment(resource).version();
        }

        /** 비활성 라인에도 설비가 연결되어 있을 수 있으므로 활성 여부는 판정하지 않습니다. */
        private boolean lineExists(String lineCode) {
            return lines.computeIfAbsent(lineCode, code -> Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM public.tc_line WHERE line_code = ?)", Boolean.class, code)));
        }

        private boolean flowAllowed(Scope scope) {
            Long version = boundVersion(scope.resourceId());
            if (scope.rowId() == null) return scope.fieldId() == null;
            String prefix = scope.resourceId() + ":model:" + version + ":flow:";
            if (!scope.rowId().startsWith(prefix)) return false;
            long flow;
            try { flow = Long.parseLong(scope.rowId().substring(prefix.length())); }
            catch (NumberFormatException invalid) { return false; }
            return flowRow(scope.resourceId(), version, flow).equals(scope.rowId())
                    && flows.computeIfAbsent(List.of(version, flow), key -> Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS(SELECT 1 FROM public.tc_model_message_flow
                                           WHERE model_version_key = ? AND message_flow_key = ?)
                            """, Boolean.class, version, flow)));
        }

        private Equipment equipment(String eqpId) {
            return equipment.computeIfAbsent(eqpId, id -> {
                List<Long> versions = jdbc.query("SELECT model_version_key FROM public.tc_eqp WHERE eqp_id = ?",
                        (row, index) -> row.getObject(1, Long.class), id);
                return versions.isEmpty() ? new Equipment(false, null) : new Equipment(true, versions.getFirst());
            });
        }
    }

    private record Equipment(boolean exists, Long version) {}

    private record Policy(boolean active, Set<String> codes, Map<String, Set<String>> blocks) {
        private static final Policy INACTIVE = new Policy(false, Set.of(), Map.of());

        private Set<String> blocked(String toolId) { return blocks.getOrDefault(toolId, Set.of()); }
    }

    private Policy policy(String subject) {
        Long user = userPk(subject);
        if (user == null || users.findByUserPk(user).filter(account -> account.status() == UiUserStatus.ACTIVE).isEmpty()) {
            return Policy.INACTIVE;
        }
        var groups = new HashSet<Long>();
        var codes = new HashSet<String>();
        jdbc.query("""
                SELECT m.group_id, p.perm_code
                  FROM public.tc_user_group_member m
                  JOIN public.tc_user_group g ON g.group_id = m.group_id AND g.is_active
                  LEFT JOIN public.tc_user_group_permission gp ON gp.group_id = g.group_id
                  LEFT JOIN public.tc_ui_permission p ON p.perm_id = gp.perm_id AND p.is_active
                 WHERE m.user_pk = ?
                """, row -> {
            groups.add(row.getLong(1));
            String code = row.getString(2);
            if (code != null) codes.add(code);
        }, user);
        // 기존 포트 경로와 활성 그룹으로부터 온 코드의 교집합만 보호 자료에 사용합니다.
        codes.retainAll(permissions.findPermissionCodesByUserPk(user));
        var blocks = new HashMap<String, Set<String>>();
        jdbc.query("SELECT tool_id, field_id FROM public.tc_ai_field_block WHERE group_id = ANY(?)",
                statement -> statement.setArray(1, statement.getConnection().createArrayOf("bigint", groups.toArray())),
                row -> { blocks.computeIfAbsent(row.getString(1), key -> new HashSet<>()).add(row.getString(2)); });
        return new Policy(true, Set.copyOf(codes), blocks);
    }

    private long lockPolicy(Instant expiresAt) {
        if (!live(expiresAt)) throw new IllegalStateException("AI 권한 판정 기한이 지났습니다.");
        long milliseconds = Math.clamp(java.time.Duration.between(Instant.now(), expiresAt).toMillis(), 1, 5_000);
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, milliseconds + "ms");
        return Objects.requireNonNull(jdbc.queryForObject("SELECT public.tc_ai_lock_policy()", Long.class));
    }

    private static Long userPk(String subject) {
        if (subject == null || !subject.matches("[1-9][0-9]{0,18}")) return null;
        try { return Long.valueOf(subject); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static boolean live(Instant expiry) { return Instant.now().isBefore(expiry); }
    private static OffsetDateTime sqlTime(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
}
