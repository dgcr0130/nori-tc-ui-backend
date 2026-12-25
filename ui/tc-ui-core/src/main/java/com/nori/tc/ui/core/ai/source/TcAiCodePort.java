package com.nori.tc.ui.core.ai.source;

import java.time.Instant;
import java.util.Objects;

/** 소스 코드에서 이름을 찾거나 파일을 읽는 경계입니다. 기한이 지나면 예외 대신 TIMEOUT 결과를 돌려줍니다. */
public interface TcAiCodePort {
    TcAiSourceResult<Snippet> search(String symbol, Instant deadline);

    /**
     * 파일 하나의 줄을 순서대로 읽습니다. 이름에 맞는 파일이 여럿이면 줄 없이 후보만 돌려줍니다.
     *
     * @param file FILE 자원 값이며 {@link com.nori.tc.ui.core.port.db.TcAiPublicTool#file}이 나눕니다.
     */
    TcAiSourceResult<FilePart> read(String file, Instant deadline);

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

    /**
     * 파일의 이어지는 줄 묶음입니다. 후보이거나 빈 파일이면 줄 번호와 snippet이 모두 null입니다.
     * 줄 번호는 1부터이며 끝 줄을 포함합니다. snippet은 가리지 않은 원문이며 투영이 가립니다.
     */
    record FilePart(String ref, String repository, String path, String commit, int totalLines, Integer startLine,
                    Integer endLine, String snippet) implements TcAiSourceItem {
        public FilePart {
            TcAiSourceItem.requireRef(ref);
            Objects.requireNonNull(repository, "저장소 이름은 필수입니다.");
            Objects.requireNonNull(path, "파일 경로는 필수입니다.");
            Objects.requireNonNull(commit, "커밋은 필수입니다.");
            boolean valid = snippet == null ? startLine == null && endLine == null
                    : startLine != null && endLine != null && startLine >= 1 && startLine <= endLine && endLine <= totalLines;
            if (!valid) throw new IllegalArgumentException("파일의 줄 범위가 올바르지 않습니다.");
        }
    }
}
