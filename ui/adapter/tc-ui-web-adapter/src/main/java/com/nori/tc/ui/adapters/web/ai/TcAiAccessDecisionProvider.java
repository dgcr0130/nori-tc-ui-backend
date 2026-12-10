package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/** 스타터가 계약 지문·권한 상한을 사전 판정한 범위만 받아 TC 정책으로 범위별 판정을 돌려줍니다. */
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public final class TcAiAccessDecisionProvider implements AiAccessDecisionProvider {
    private final TcAiApprovalPort approvals;

    public TcAiAccessDecisionProvider(TcAiApprovalPort approvals) { this.approvals = approvals; }

    @Override
    public Decision decide(Request request) {
        var scopes = request.scopes().stream().map(scope -> new TcAiApprovalPort.Scope(scope.toolId(), scope.resourceId(),
                scope.rowId(), scope.fieldId(), scope.contractDigest(), scope.requiredPermissions())).toList();
        var bound = new TcAiApprovalPort.Boundary(request.systemId(), request.subject(), request.jobId(), request.purpose().name(),
                request.boundaryId(), request.attempt(), request.expiresAt(), scopes,
                request.inputDigest(), request.permissionDigest(), request.permissions());
        var result = request.purpose().sends() ? approvals.approveSend(bound) : approvals.checkCurrent(bound);
        var verdicts = result.verdicts().stream()
                .map(verdict -> verdict == TcAiApprovalPort.Verdict.ALLOW ? Verdict.ALLOW : Verdict.DENY).toList();
        return new Decision(verdicts, result.revision(), result.id());
    }

    @Override
    public boolean consumeQuery(QueryUse use) {
        var registered = TcAiPublicTool.find(use.toolId());
        if (registered == null) return false;
        String resource = registered.resource(use.subject(), use.arguments());
        if (resource == null || (registered == TcAiPublicTool.SELF && !use.targets().isEmpty())
                || use.targets().stream().anyMatch(target -> !resource.equals(target.ref()))) return false;
        return approvals.consumeQuery(new TcAiApprovalPort.QueryUse(use.decisionId(), use.systemId(), use.subject(),
                use.jobId(), use.permissionDigest(), use.toolId(), resource, use.inputDigest(), use.contractDigest(), use.expiresAt()));
    }
}
