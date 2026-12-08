package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public final class TcAiAccessDecisionProvider implements AiAccessDecisionProvider {
    private static final Map<String, Contract> CONTRACTS = Map.of(
            TcAiApprovalPort.FLOW_TOOL, new Contract("eqp:string", "identity.messageName:string,identity.workflowName:string", TcAiApprovalPort.FLOW_PERMISSIONS),
            "document.user", new Contract("document.user.v1", "permission.v1", Set.of("AI_DOC_READ")),
            "document.admin", new Contract("document.admin.v1", "permission.v1", Set.of("AI_DOC_READ", "AI_ADMIN_DOC_READ")));
    private final TcAiApprovalPort approvals;

    public TcAiAccessDecisionProvider(TcAiApprovalPort approvals) { this.approvals = approvals; }

    @Override public Contract contract(String tool) { return CONTRACTS.get(tool); }

    @Override
    public Decision decide(Request request) {
        var scopes = request.scopes().stream().map(scope -> new TcAiApprovalPort.Scope(scope.toolId(), scope.resourceId(),
                scope.rowId(), scope.fieldId(), scope.contractDigest(), CONTRACTS.get(scope.toolId()).requiredPermissions())).toList();
        var bound = new TcAiApprovalPort.Boundary(request.systemId(), request.subject(), request.jobId(), request.purpose().name(),
                request.boundaryId(), request.attempt(), request.registrationRevision(), request.expiresAt(), scopes,
                request.inputDigest(), request.permissionDigest(), request.permissions());
        var result = request.purpose().sends() ? approvals.approveSend(bound) : approvals.checkCurrent(bound);
        return new Decision(result.allowed() ? Verdict.ALLOW : Verdict.DENY, result.revision(), result.id());
    }

    @Override
    public boolean consumeQuery(QueryUse use) {
        var eqp = use.arguments().get("eqp");
        return TcAiApprovalPort.FLOW_TOOL.equals(use.toolId()) && use.arguments().keySet().equals(Set.of("eqp"))
                && eqp instanceof String resource && approvals.consumeQuery(new TcAiApprovalPort.QueryUse(use.decisionId(),
                use.systemId(), use.subject(), use.jobId(), use.permissionDigest(), use.toolId(), resource, use.inputDigest(), use.registrationRevision(), use.expiresAt()));
    }
}
