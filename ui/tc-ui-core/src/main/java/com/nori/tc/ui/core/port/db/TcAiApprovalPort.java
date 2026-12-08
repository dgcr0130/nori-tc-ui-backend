package com.nori.tc.ui.core.port.db;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 승인 및 로컬 읽기 정책을 동일 TC DB 정본에 연결합니다. */
public interface TcAiApprovalPort {
    String FLOW_TOOL = "tc.model.flows";
    String WORKFLOW_FIELD = "identity.workflowName";
    String MESSAGE_FIELD = "identity.messageName";
    Set<String> FLOW_FIELDS = Set.of(WORKFLOW_FIELD, MESSAGE_FIELD);
    Set<String> FLOW_PERMISSIONS = Set.of("EQP_READ", "MODEL_READ");

    record Scope(String toolId, String resourceId, String rowId, String fieldId, String contractDigest,
                 Set<String> requiredPermissions) {
        public Scope { requiredPermissions = Set.copyOf(requiredPermissions); }
    }

    record Boundary(String systemId, String subject, String jobId, String purpose, UUID boundaryId, int attempt,
                    String registrationRevision, Instant expiresAt, List<Scope> scopes, String inputDigest,
                    String permissionDigest, Set<String> permissions) {
        public Boundary {
            scopes = List.copyOf(scopes);
            permissions = Set.copyOf(permissions);
        }
    }

    record QueryUse(UUID decisionId, String systemId, String subject, String jobId, String permissionDigest,
                    String toolId, String resourceId, String inputDigest, String registrationRevision, Instant expiresAt) {}

    record Decision(boolean allowed, long revision, UUID id) {}

    record FlowAccess(long modelVersionKey, Map<Long, Set<String>> fieldsByFlow) {
        public FlowAccess { fieldsByFlow = Map.copyOf(fieldsByFlow); }
    }

    Decision approveSend(Boundary boundary);
    Decision checkCurrent(Boundary boundary);
    boolean consumeQuery(QueryUse use);

    <T> T readFlows(String subject, Set<String> ceiling, String eqpId, Instant expiresAt,
                    Function<FlowAccess, T> read, T denied);

    record PublicAccess(Map<String, Set<String>> fieldsByRow, Set<String> currentPermissions) {
        public PublicAccess {
            fieldsByRow = Map.copyOf(fieldsByRow);
            currentPermissions = Set.copyOf(currentPermissions);
        }
    }

    <T> T readPublic(String subject, Set<String> ceiling, TcAiPublicTool tool, String resource,
                     Instant expiresAt, Function<PublicAccess, T> read, T denied);

    static String flowRow(String eqpId, long version, long flowId) {
        return eqpId + ":model:" + version + ":flow:" + flowId;
    }
}
