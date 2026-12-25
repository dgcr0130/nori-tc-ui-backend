package com.nori.tc.ui.core.modelchange;

import java.util.List;

/** 변경안을 검사한 결과입니다. 저장했으면 {@code proposal}이 있고, 거절했으면 {@code problems}가 하나 이상 있습니다. */
public record ModelProposalAnswer(ModelProposal proposal, List<String> problems) {
    public ModelProposalAnswer {
        problems = List.copyOf(problems);
    }
}
