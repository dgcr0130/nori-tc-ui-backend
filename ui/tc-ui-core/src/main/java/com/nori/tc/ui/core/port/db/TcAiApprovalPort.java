package com.nori.tc.ui.core.port.db;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * 승인 및 로컬 읽기 정책을 동일 TC DB 정본에 연결합니다.
 * 정책 잠금 시간 초과·기한 경과·DB 오류는 예외로 전파하며, 호출 측 스타터가 이를 UNKNOWN으로 바꿉니다.
 */
public interface TcAiApprovalPort {
    String FLOW_TOOL = TcAiPublicTool.FLOWS.id();
    String WORKFLOW_FIELD = "identity.workflowName";
    String MESSAGE_FIELD = "identity.messageName";
    Set<String> FLOW_FIELDS = TcAiPublicTool.FLOWS.fields();
    Set<String> FLOW_PERMISSIONS = TcAiPublicTool.FLOWS.permissions();

    enum Verdict { ALLOW, DENY }

    record Scope(String toolId, String resourceId, String rowId, String fieldId, String contractDigest,
                 Set<String> requiredPermissions) {
        public Scope { requiredPermissions = Set.copyOf(requiredPermissions); }
    }

    record Boundary(String systemId, String subject, String jobId, String purpose, UUID boundaryId, int attempt,
                    Instant expiresAt, List<Scope> scopes, String inputDigest, String permissionDigest,
                    Set<String> permissions) {
        public Boundary {
            scopes = List.copyOf(scopes);
            permissions = Set.copyOf(permissions);
        }
    }

    record QueryUse(UUID decisionId, String systemId, String subject, String jobId, String permissionDigest,
                    String toolId, String resourceId, String inputDigest, String contractDigest, Instant expiresAt) {}

    /** {@code verdicts.get(i)}는 {@code scopes.get(i)}의 판정입니다. */
    record Decision(List<Verdict> verdicts, long revision, UUID id) {
        public Decision { verdicts = List.copyOf(verdicts); }
    }

    record FlowAccess(long modelVersionKey, Map<Long, Set<String>> fieldsByFlow) {
        public FlowAccess { fieldsByFlow = Map.copyOf(fieldsByFlow); }
    }

    /** 모든 범위가 ALLOW일 때만 승인 원장에 기록합니다. 원장 삽입이 0행이면 {@link IllegalStateException}입니다. */
    Decision approveSend(Boundary boundary);
    Decision checkCurrent(Boundary boundary);
    boolean consumeQuery(QueryUse use);

    /** @param resource 설비 ID이며, 그 이름의 설비가 없으면 모델 이름 */
    <T> T readFlows(String subject, Set<String> ceiling, String resource, Instant expiresAt,
                    Function<FlowAccess, T> read, T denied);

    /**
     * 같은 도구의 모든 항목에 같은 가시 필드를 적용합니다.
     * {@code modelVersionKey}는 모델에 묶인 도구에서만 값이 있고, MODEL 투영은 그 버전의 행만 남깁니다.
     */
    record PublicAccess(Set<String> visibleFields, Set<String> currentPermissions, Long modelVersionKey) {
        public PublicAccess {
            visibleFields = Set.copyOf(visibleFields);
            currentPermissions = Set.copyOf(currentPermissions);
        }
    }

    <T> T readPublic(String subject, Set<String> ceiling, TcAiPublicTool tool, String resource,
                     Instant expiresAt, Function<PublicAccess, T> read, T denied);

    static String flowRow(String resource, long version, long flowId) {
        return resource + ":model:" + version + ":flow:" + flowId;
    }

    /** MODEL 도구 항목 참조가 주어진 모델 버전의 행인지 판단합니다. */
    static boolean modelRow(Long version, String row) {
        return version != null && (row.equals(version.toString()) || row.startsWith(version + ":"));
    }
}
