package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;

/** 소스 코드에서 이름을 찾는 경계입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다. */
public interface TcAiCodePort {
    TcAiSourceResult<Snippet> search(String symbol, Instant deadline);

    /** 줄 번호는 1부터이며 끝 줄을 포함합니다. snippet은 가리지 않은 원문이며 투영이 가립니다. */
    record Snippet(String ref, String repository, String path, String commit, int startLine, int endLine,
                   String snippet) implements TcAiSourceItem {
        public Snippet {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(repository, "저장소 이름은 필수입니다.");
            Objects.requireNonNull(path, "파일 경로는 필수입니다.");
            Objects.requireNonNull(commit, "커밋은 필수입니다.");
            Objects.requireNonNull(snippet, "코드 조각은 필수입니다.");
            if (startLine < 1 || endLine < startLine) throw new IllegalArgumentException("코드 조각의 줄 범위가 올바르지 않습니다.");
        }
    }
}
