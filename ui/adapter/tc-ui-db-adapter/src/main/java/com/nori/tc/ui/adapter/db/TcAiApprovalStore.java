package com.nori.tc.ui.adapter.db;

import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.domain.auth.UiUserStatus;
import static com.nori.tc.ui.core.port.db.TcAiApprovalPort.flowRow;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
            UUID id = UUID.randomUUID();
            Long version = null;
            if (boundary.purpose().equals("QUERY_SEND") && !boundary.scopes().isEmpty()) {
                var scope = boundary.scopes().getFirst();
                if (modelBound(scope.toolId()) && scope.rowId() == null) version = model(scope.resourceId());
            }
            boolean query = boundary.purpose().equals("QUERY_SEND");
            var queryScope = boundary.scopes().isEmpty() ? null : boundary.scopes().getFirst();
            if (!allowed(boundary) || query && (queryScope == null || queryScope.rowId() != null
                    || (modelBound(queryScope.toolId()) ? version == null : TcAiPublicTool.find(queryScope.toolId()) == null))) {
                return new Decision(false, revision, id);
            }
            int inserted = jdbc.update("""
                    INSERT INTO public.tc_ai_send_approval
                        (decision_id, system_id, subject, job_id, purpose, boundary_id, attempt, registration_revision,
                         expires_at, policy_revision, scopes, input_digest, permission_digest, resource_model_version)
                    SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?
                    WHERE clock_timestamp() < ?
                    ON CONFLICT (system_id, job_id, purpose, boundary_id, attempt) DO NOTHING
                    """, id, boundary.systemId(), boundary.subject(), boundary.jobId(), boundary.purpose(),
                    boundary.boundaryId(), boundary.attempt(), boundary.registrationRevision(), sqlTime(boundary.expiresAt()),
                    revision, json.writeValueAsString(boundary.scopes()), boundary.inputDigest(), boundary.permissionDigest(),
                    version, sqlTime(boundary.expiresAt()));
            return new Decision(inserted == 1, revision, id);
        }));
    }

    @Override
    public Decision checkCurrent(Boundary boundary) {
        return Objects.requireNonNull(transaction.execute(status -> {
            long revision = lockPolicy(boundary.expiresAt());
            return new Decision(allowed(boundary) && live(boundary.expiresAt()), revision, UUID.randomUUID());
        }));
    }

    @Override
    public boolean consumeQuery(QueryUse use) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            // 소비는 정확히 한 번이며 현재 설비가 승인 시점과 같은 모델에 연결되어야 합니다.
            lockPolicy(use.expiresAt());
            return jdbc.update("""
                    INSERT INTO public.tc_ai_query_consumption (decision_id)
                    SELECT a.decision_id FROM public.tc_ai_send_approval a
                    WHERE a.decision_id = ? AND a.system_id = ? AND a.subject = ? AND a.job_id = ?
                      AND a.permission_digest = ? AND a.input_digest = ? AND a.purpose = 'QUERY_SEND'
                      AND a.registration_revision = ?
                      AND a.scopes->0->>'toolId' = ? AND a.scopes->0->>'resourceId' = ?
                      AND (a.resource_model_version IS NULL OR EXISTS (
                          SELECT 1 FROM public.tc_eqp e
                           WHERE e.eqp_id = ? AND e.model_version_key = a.resource_model_version))
                      AND clock_timestamp() < a.expires_at
                    ON CONFLICT DO NOTHING
                    """, use.decisionId(), use.systemId(), use.subject(), use.jobId(),
                    use.permissionDigest(), use.inputDigest(), use.registrationRevision(), use.toolId(), use.resourceId(),
                    use.resourceId()) == 1;
        }));
    }

    @Override
    public <T> T readFlows(String subject, Set<String> ceiling, String eqpId, Instant expiresAt,
                           Function<FlowAccess, T> read, T denied) {
        return transaction.execute(status -> {
            lockPolicy(expiresAt);
            Long user = userPk(subject);
            if (user == null || !ceiling.containsAll(FLOW_PERMISSIONS) || !current(user).containsAll(FLOW_PERMISSIONS)
                    || !granted(user, FLOW_TOOL, eqpId, "", "")) return denied;
            Long version = model(eqpId);
            if (version == null || !live(expiresAt)) return denied;
            var flows = new LinkedHashMap<Long, Set<String>>();
            var ids = jdbc.queryForList("""
                    SELECT message_flow_key FROM public.tc_model_message_flow
                    WHERE model_version_key = ? ORDER BY message_flow_key
                    """, Long.class, version);
            for (long id : ids) {
                String row = flowRow(eqpId, version, id);
                if (!granted(user, FLOW_TOOL, eqpId, row, "")) continue;
                var fields = jdbc.queryForList("""
                        SELECT field_id FROM public.tc_ai_public_scope WHERE user_pk = ? AND tool_id = ?
                        AND resource_id = ? AND row_id = ? AND field_id <> ''
                        """, String.class, user, FLOW_TOOL, eqpId, row);
                var visible = fields.stream().filter(FLOW_FIELDS::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
                if (!visible.isEmpty()) flows.put(id, visible);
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
            Long user = userPk(subject);
            if (user == null || !ceiling.containsAll(tool.permissions()) || !publicResource(user, subject, tool, resource)) {
                return denied;
            }
            Set<String> codes = current(user);
            if (!codes.containsAll(tool.permissions())) return denied;
            Map<String, Set<String>> rows = new LinkedHashMap<>();
            jdbc.query("""
                    SELECT f.row_id, f.field_id FROM public.tc_ai_public_scope f
                    JOIN public.tc_ai_public_scope r
                      ON (r.user_pk, r.tool_id, r.resource_id, r.row_id, r.field_id)
                       = (f.user_pk, f.tool_id, f.resource_id, f.row_id, '')
                    WHERE f.user_pk = ? AND f.tool_id = ? AND f.resource_id = ?
                      AND f.row_id <> '' AND f.field_id <> ''
                    """, result -> {
                String field = result.getString(2);
                if (tool.fields().contains(field)) rows.computeIfAbsent(result.getString(1),
                        key -> new java.util.HashSet<>()).add(field);
            }, user, tool.id(), resource);
            if (tool == TcAiPublicTool.MODEL) {
                Long version = model(resource);
                if (version == null) return denied;
                rows.keySet().removeIf(row -> !modelRow(version, row));
            }
            rows.replaceAll((row, fields) -> Set.copyOf(fields));
            T result = read.apply(new PublicAccess(rows, codes));
            return live(expiresAt) ? result : denied;
        }));
    }

    private boolean allowed(Boundary boundary) {
        Long user = userPk(boundary.subject());
        if (user == null || !active(user) || boundary.scopes().isEmpty() || !live(boundary.expiresAt())) return false;
        Set<String> current = current(user);
        for (Scope scope : boundary.scopes()) {
            var tool = TcAiPublicTool.find(scope.toolId());
            if (!boundary.permissions().containsAll(scope.requiredPermissions()) || !current.containsAll(scope.requiredPermissions())) {
                return false;
            }
            if (FLOW_TOOL.equals(scope.toolId())) {
                if (!flowAllowed(user, scope)) return false;
            } else if (tool != null) {
                if (!tool.permissions().equals(scope.requiredPermissions())
                        || !publicResource(user, boundary.subject(), tool, scope.resourceId())
                        || scope.rowId() != null && (tool == TcAiPublicTool.MODEL
                            && !modelRow(model(scope.resourceId()), scope.rowId())
                            || !granted(user, tool.id(), scope.resourceId(), scope.rowId(), "")
                            || scope.fieldId() != null && (!tool.fields().contains(scope.fieldId())
                                || !granted(user, tool.id(), scope.resourceId(), scope.rowId(), scope.fieldId())))) return false;
            } else if (!documentAllowed(scope)) {
                return false;
            }
        }
        return true;
    }

    private static boolean modelBound(String toolId) {
        return FLOW_TOOL.equals(toolId) || TcAiPublicTool.MODEL.id().equals(toolId);
    }

    private static boolean modelRow(Long version, String row) {
        return version != null && (row.equals(version.toString()) || row.startsWith(version + ":"));
    }

    private boolean publicResource(long user, String subject, TcAiPublicTool tool, String resource) {
        boolean exists = tool == TcAiPublicTool.SELF ? resource.equals("actor:" + subject)
                : Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM public.tc_eqp WHERE eqp_id = ?)", Boolean.class, resource));
        return exists && active(user) && granted(user, tool.id(), resource, "", "");
    }

    private boolean flowAllowed(long user, Scope scope) {
        if (!FLOW_PERMISSIONS.equals(scope.requiredPermissions()) || !granted(user, FLOW_TOOL, scope.resourceId(), "", "")) return false;
        Long version = model(scope.resourceId());
        if (version == null) return false;
        if (scope.rowId() == null) return scope.fieldId() == null;
        String prefix = scope.resourceId() + ":model:" + version + ":flow:";
        if (!scope.rowId().startsWith(prefix) || !granted(user, FLOW_TOOL, scope.resourceId(), scope.rowId(), "")) return false;
        long flow;
        try { flow = Long.parseLong(scope.rowId().substring(prefix.length())); }
        catch (NumberFormatException invalid) { return false; }
        if (!flowRow(scope.resourceId(), version, flow).equals(scope.rowId()) || !Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM public.tc_model_message_flow WHERE model_version_key = ? AND message_flow_key = ?)
                """, Boolean.class, version, flow))) return false;
        return scope.fieldId() == null || FLOW_FIELDS.contains(scope.fieldId())
                && granted(user, FLOW_TOOL, scope.resourceId(), scope.rowId(), scope.fieldId());
    }

    private static boolean documentAllowed(Scope scope) {
        if (scope.rowId() != null || scope.fieldId() != null) return false;
        return switch (scope.toolId()) {
            case "document.user" -> scope.resourceId().equals("user") && scope.requiredPermissions().equals(Set.of("AI_DOC_READ"));
            case "document.admin" -> scope.resourceId().equals("admin")
                    && scope.requiredPermissions().equals(Set.of("AI_DOC_READ", "AI_ADMIN_DOC_READ"));
            default -> false;
        };
    }

    private Set<String> current(long user) {
        if (!active(user)) return Set.of();
        Set<String> existing = permissions.findPermissionCodesByUserPk(user);
        // 기존 포트 경로와 활성 그룹으로부터 온 코드의 교집합만 보호 자료에 사용합니다.
        return jdbc.queryForList("""
                SELECT DISTINCT p.perm_code FROM public.tc_user_group_member m
                JOIN public.tc_user_group g ON g.group_id = m.group_id AND g.is_active
                JOIN public.tc_user_group_permission gp ON gp.group_id = g.group_id
                JOIN public.tc_ui_permission p ON p.perm_id = gp.perm_id AND p.is_active
                WHERE m.user_pk = ?
                """, String.class, user).stream().filter(existing::contains).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private boolean active(long user) {
        return users.findByUserPk(user).filter(account -> account.status() == UiUserStatus.ACTIVE).isPresent();
    }

    private long lockPolicy(Instant expiresAt) {
        if (!live(expiresAt)) throw new IllegalStateException("AI 권한 판정 기한이 지났습니다.");
        long milliseconds = Math.clamp(java.time.Duration.between(Instant.now(), expiresAt).toMillis(), 1, 5_000);
        jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, milliseconds + "ms");
        return Objects.requireNonNull(jdbc.queryForObject("SELECT public.tc_ai_lock_policy()", Long.class));
    }

    private Long model(String eqpId) {
        return jdbc.queryForList("SELECT model_version_key FROM public.tc_eqp WHERE eqp_id = ?", Long.class, eqpId)
                .stream().findFirst().orElse(null);
    }

    private boolean granted(long user, String tool, String resource, String row, String field) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM public.tc_ai_public_scope
                    WHERE user_pk = ? AND tool_id = ? AND resource_id = ? AND row_id = ? AND field_id = ?)
                """, Boolean.class, user, tool, resource, row, field));
    }

    private static Long userPk(String subject) {
        if (subject == null || !subject.matches("[1-9][0-9]{0,18}")) return null;
        try { return Long.valueOf(subject); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static boolean live(Instant expiry) { return Instant.now().isBefore(expiry); }
    private static OffsetDateTime sqlTime(Instant instant) { return instant.atOffset(ZoneOffset.UTC); }
}
