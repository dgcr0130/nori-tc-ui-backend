package com.nori.tc.ui.adapters.gitlab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** 읽기 토큰 파일입니다. 토큰을 교체하면 재기동 없이 쓰도록 검색마다 다시 읽습니다. */
final class GitlabToken {
    private final Path file;

    GitlabToken(final String file) {
        this.file = Path.of(file.strip());
    }

    /** 앞뒤 공백과 줄바꿈은 떼고 돌려줍니다. 오류 문구에 값을 담지 않습니다. */
    String read() {
        final String token;
        try {
            token = Files.readString(file).strip();
        } catch (IOException unreadable) {
            throw new IllegalStateException("tc.ui.ai.gitlab.token-file 을 읽을 수 없습니다. 경로=" + file, unreadable);
        }
        if (token.isEmpty()) {
            throw new IllegalStateException("tc.ui.ai.gitlab.token-file 이 비어 있습니다. 경로=" + file);
        }
        if (!token.chars().allMatch(c -> c > ' ' && c < 127)) {
            throw new IllegalStateException("tc.ui.ai.gitlab.token-file 의 토큰에 공백·제어 문자나 ASCII가 아닌 문자가 있습니다. 경로=" + file);
        }
        return token;
    }
}
