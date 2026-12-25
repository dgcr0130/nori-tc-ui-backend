package com.nori.tc.ui.adapters.web.controller;

import com.nori.tc.ui.adapters.web.dto.response.ApiResponse;
import com.nori.tc.ui.adapters.web.dto.response.ModelProposalResponse;
import com.nori.tc.ui.core.modelchange.ModelProposal;
import com.nori.tc.ui.core.modelchange.ModelProposalService;
import com.nori.tc.ui.domain.auth.UserPrincipal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** AI가 만든 모델 변경안을 제안한 사람에게 보여 주고, 그 사람이 누르면 편집본에 저장합니다. */
@RestController
@RequestMapping("/api/model/ai-proposals/{proposalId}")
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class ModelProposalController {
    private final ModelProposalService proposals;

    public ModelProposalController(final ModelProposalService proposals) {
        this.proposals = Objects.requireNonNull(proposals, "proposals is null");
    }

    @GetMapping
    public ResponseEntity<ApiResponse<ModelProposalResponse>> find(@PathVariable final UUID proposalId,
                                                                   final Authentication authentication) {
        return response(proposals.find(proposalId, user(authentication).userPk()));
    }

    @PostMapping("/apply")
    public ResponseEntity<ApiResponse<ModelProposalResponse>> apply(@PathVariable final UUID proposalId,
                                                                    final Authentication authentication) {
        var user = user(authentication);
        return response(proposals.apply(proposalId, user.userPk(), user.userId()));
    }

    /** 인가 필터가 로그인 사용자만 통과시키므로 다른 주체는 조립 오류입니다. */
    private static UserPrincipal user(final Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof UserPrincipal user) return user;
        throw new IllegalStateException("로그인 사용자를 확인할 수 없습니다.");
    }

    private static ResponseEntity<ApiResponse<ModelProposalResponse>> response(final ModelProposal proposal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(ApiResponse.success(ModelProposalResponse.from(proposal, Instant.now())));
    }
}
