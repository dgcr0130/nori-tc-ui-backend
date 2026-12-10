package com.nori.tc.ui.core.port.db;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** TC 문서 구획 계약의 유일 정의입니다. 처리기가 없고 구획마다 고정 자원 하나만 판정합니다. */
public enum TcAiDocumentScope {
    USER("document.user", "user", "document.user.v1", "permission.v1", "AI_DOC_READ"),
    ADMIN("document.admin", "admin", "document.admin.v1", "permission.v1", "AI_DOC_READ", "AI_ADMIN_DOC_READ");

    private static final Map<String, TcAiDocumentScope> BY_ID = Arrays.stream(values())
            .collect(Collectors.toUnmodifiableMap(TcAiDocumentScope::id, scope -> scope));

    private final String id;
    private final String resource;
    private final String input;
    private final String output;
    private final Set<String> permissions;

    TcAiDocumentScope(String id, String resource, String input, String output, String... permissions) {
        this.id = id;
        this.resource = resource;
        this.input = input;
        this.output = output;
        this.permissions = Set.of(permissions);
    }

    public String id() { return id; }
    public String resource() { return resource; }
    public String input() { return input; }
    public String output() { return output; }
    public Set<String> permissions() { return permissions; }

    public static TcAiDocumentScope find(String id) { return BY_ID.get(id); }
}
