package com.nori.tc.ui.adapters.web.ai;

import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;

/**
 * 공개 투영 시험용 판정 포트입니다. 호출 권한 상한이 도구 권한을 덮으면 차단 필드를 뺀 계약 필드를 모두 보이게 합니다.
 * 송신·판정·소비·Flow 읽기는 이 대역의 책임이 아니므로 호출되면 실패합니다.
 */
final class TcAiVisibleApprovals implements TcAiApprovalPort {
    private final Set<String> blocked;
    private final Long modelVersion;

    TcAiVisibleApprovals(Set<String> blocked, Long modelVersion) {
        this.blocked = Set.copyOf(blocked);
        this.modelVersion = modelVersion;
    }

    @Override
    public <T> T readPublic(String subject, Set<String> ceiling, TcAiPublicTool tool, String resource,
                            Instant expiresAt, Function<PublicAccess, T> read, T denied) {
        if (!ceiling.containsAll(tool.permissions())) return denied;
        var visible = new HashSet<>(tool.fields());
        visible.removeAll(blocked);
        return read.apply(new PublicAccess(visible, ceiling, tool == TcAiPublicTool.MODEL ? modelVersion : null));
    }

    @Override public Decision approveSend(Boundary boundary) { throw new UnsupportedOperationException("approveSend"); }
    @Override public Decision checkCurrent(Boundary boundary) { throw new UnsupportedOperationException("checkCurrent"); }
    @Override public boolean consumeQuery(QueryUse use) { throw new UnsupportedOperationException("consumeQuery"); }

    @Override
    public <T> T readFlows(String subject, Set<String> ceiling, String eqpId, Instant expiresAt,
                           Function<FlowAccess, T> read, T denied) {
        throw new UnsupportedOperationException("readFlows");
    }
}
