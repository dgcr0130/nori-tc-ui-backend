package com.nori.tc.ui.core.ai.source;

/** 원천 한 행입니다. */
public interface TcAiSourceItem {
    /**
     * 같은 원천 행이면 다시 읽어도 같은 참조입니다. 1~256자이며 비밀·개인정보·긴 본문을 담지 않습니다.
     */
    String ref();

    static void requireRef(String ref) {
        if (ref == null || ref.isBlank() || ref.codePointCount(0, ref.length()) > 256) {
            throw new IllegalArgumentException("원천 항목 참조는 1~256자여야 합니다.");
        }
    }
}
