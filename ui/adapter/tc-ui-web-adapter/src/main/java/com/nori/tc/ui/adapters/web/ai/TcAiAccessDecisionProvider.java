package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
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

    @Override public Contract contract(String tool) {
        var registered = TcAiPublicTool.find(tool);
        return registered == null ? CONTRACTS.get(tool)
                : new Contract(registered.input(), registered.output(), registered.permissions());
    }

    @Override
    public Decision decide(Request request) {
        var scopes = request.scopes().stream().map(scope -> new TcAiApprovalPort.Scope(scope.toolId(), scope.resourceId(),
                scope.rowId(), scope.fieldId(), scope.contractDigest(), contract(scope.toolId()).requiredPermissions())).toList();
        var bound = new TcAiApprovalPort.Boundary(request.systemId(), request.subject(), request.jobId(), request.purpose().name(),
                request.boundaryId(), request.attempt(), request.registrationRevision(), request.expiresAt(), scopes,
                request.inputDigest(), request.permissionDigest(), request.permissions());
        var result = request.purpose().sends() ? approvals.approveSend(bound) : approvals.checkCurrent(bound);
        return new Decision(result.allowed() ? Verdict.ALLOW : Verdict.DENY, result.revision(), result.id());
    }

    @Override
    public boolean consumeQuery(QueryUse use) {
        var registered = TcAiPublicTool.find(use.toolId());
        String resource;
        if (registered != null) {
            resource = registered.resource(use.subject(), use.arguments());
        } else if (TcAiApprovalPort.FLOW_TOOL.equals(use.toolId()) && use.arguments().keySet().equals(Set.of("eqp"))
                && use.arguments().get("eqp") instanceof String eqp) {
            resource = eqp;
        } else {
            return false;
        }
        if (resource == null || (registered == TcAiPublicTool.SELF && !use.targets().isEmpty())
                || use.targets().stream().anyMatch(target -> !resource.equals(target.ref()))) return false;
        return approvals.consumeQuery(new TcAiApprovalPort.QueryUse(use.decisionId(), use.systemId(), use.subject(),
                use.jobId(), use.permissionDigest(), use.toolId(), resource, use.inputDigest(), use.registrationRevision(), use.expiresAt()));
    }
}
