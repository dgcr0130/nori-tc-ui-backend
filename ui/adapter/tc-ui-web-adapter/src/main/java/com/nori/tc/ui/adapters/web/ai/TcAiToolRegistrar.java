package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 도구 처리기를 계약에 등록하고, 읽기 전후의 권한 판정과 공개 필드 투영을 모든 도구에 똑같이 적용합니다. */
final class TcAiToolRegistrar {
    /** 투영이 값을 뺐음을 알리는 누락 사유입니다. */
    static final String PROJECTION_REASON = "publicProjection";
    /** 브로커가 목록 필드에 허용하는 최대 원소 수입니다. */
    private static final int MAX_LIST_SIZE = 100;
    private static final Pattern CONTROL = Pattern.compile("\\p{Cc}");
    /** 브로커가 가림 규칙과 관계없이 받는 행 지문 참조입니다. {@code host.py}의 {@code CANONICAL_ROW}와 같습니다. */
    private static final Pattern CANONICAL_ROW = Pattern.compile("(?:[A-Za-z][A-Za-z0-9_-]{0,63}:){1,4}[0-9a-f]{64}");
    private final TcAiApprovalPort approvals;

    TcAiToolRegistrar(TcAiApprovalPort approvals) { this.approvals = approvals; }

    static AiToolContract contract(TcAiPublicTool tool) {
        return new AiToolContract(tool.input(), tool.output(), tool.permissions());
    }

    /** 처리기는 인자 이름과 자원 형식이 계약에 맞고 권한이 있을 때만 호출됩니다. */
    AiToolRegistration registered(TcAiPublicTool tool, Function<AiToolCall, AiToolResult> read) {
        return AiToolRegistration.of(tool.id(), contract(tool), call -> {
            String resource = tool.resource(call.subject(), call.arguments());
            if (resource == null) return TcAiToolResults.invalidInput();
            var denied = TcAiToolResults.of(AiToolResult.Status.DENIED, List.of(), List.of());
            if (!approvals.readPublic(call.subject(), call.permissionCodes(), tool, resource, call.deadline(),
                    grant -> true, false)) return denied;
            // 기존 Redis/업무 읽기를 수행하는 동안 권한 정책 잠금을 쥐지 않습니다.
            var original = read.apply(call);
            return approvals.readPublic(call.subject(), call.permissionCodes(), tool, resource, call.deadline(),
                    grant -> project(original, grant, tool), denied);
        });
    }

    static AiToolResult project(AiToolResult original, TcAiApprovalPort.PublicAccess grant, TcAiPublicTool tool) {
        var items = new ArrayList<AiToolItem>();
        var reasons = new LinkedHashSet<>(original.missingFields());
        boolean omitted = false;
        boolean limited = false;
        for (AiToolItem item : original.items()) {
            // 브로커는 참조가 가림 규칙에 걸리는 행을 통째로 버리므로 여기서 빼고 누락으로 알립니다.
            if (!safeRef(item.ref())
                    || tool == TcAiPublicTool.MODEL && !TcAiApprovalPort.modelRow(grant.modelVersionKey(), item.ref())) {
                omitted = true;
                continue;
            }
            Map<String, Object> values = new LinkedHashMap<>();
            boolean timeShown = false;
            // 브로커용 본문은 승인받은 자료에서 새로 만들고 레거시 원문을 사용하지 않습니다.
            for (String field : tool.fields()) {
                Object source = sourceValue(tool, item, field);
                if (source == null) continue;
                if (!grant.visibleFields().contains(field)) { omitted = true; continue; }
                if (tool == TcAiPublicTool.SELF && field.equals("permissionCodes")) {
                    source = grant.currentPermissions().stream().sorted().toList();
                }
                Object value = publicValue(tool, field, source);
                // 원천에 있던 값을 버리고 전부 읽었다고 하면 자료가 없는 것으로 확정됩니다.
                omitted |= dropped(source, value);
                if (value == null) continue;
                if (value instanceof List<?> list && list.size() > MAX_LIST_SIZE) {
                    value = list.subList(0, MAX_LIST_SIZE);
                    reasons.add(field + ".itemLimit");
                    limited = true;
                }
                put(values, field, value);
                timeShown |= field.equals(tool.timeField());
            }
            if (!values.isEmpty()) items.add(TcAiToolResults.item(item.ref(), values, timeShown ? item.time() : null));
        }
        if (items.isEmpty() && (omitted || !original.items().isEmpty())) {
            return TcAiToolResults.of(AiToolResult.Status.DENIED, List.of(), List.of());
        }
        if (omitted) reasons.add(PROJECTION_REASON);
        var status = omitted || limited ? AiToolResult.Status.PARTIAL : original.status();
        return new AiToolResult(status, items, List.copyOf(reasons), original.warnings(), original.retentionMeta());
    }

    private static void put(Map<String, Object> values, String field, Object value) {
        String[] path = field.split("\\.", 2);
        if (path.length == 1) {
            values.put(field, value);
            return;
        }
        @SuppressWarnings("unchecked")
        var parent = (Map<String, Object>) values.computeIfAbsent(path[0], key -> new LinkedHashMap<>());
        parent.put(path[1], value);
    }

    private static Object sourceValue(TcAiPublicTool tool, AiToolItem item, String field) {
        if (field.equals(tool.timeField()) && item.time() != null) return item.time().toString();
        String[] path = field.split("\\.", 2);
        Object value = item.values().get(path[0]);
        return path.length == 2 ? value instanceof Map<?, ?> nested ? nested.get(path[1]) : null : value;
    }

    /** 내보낼 수 없는 값이면 null입니다. */
    private static Object publicValue(TcAiPublicTool tool, String field, Object source) {
        return switch (source) {
            case String text when tool.textFields().contains(field) -> TcAiTextMasker.mask(text);
            // 브로커처럼 시각에는 문자열 안전 검사를 하지 않습니다. 소수 초가 전화번호 모양과 겹칠 수 있습니다.
            case String text when tool.fieldType(field) != TcAiPublicTool.FieldType.INSTANT && !safePublicString(text) -> null;
            case List<?> list -> {
                var safe = list.stream().filter(String.class::isInstance).map(String.class::cast)
                        .filter(TcAiToolRegistrar::safePublicString).toList();
                // 원소를 모두 버린 목록을 빈 목록으로 내보내면 0건으로 읽힙니다.
                yield safe.isEmpty() && dropped(list, safe) ? null : safe;
            }
            default -> source;
        };
    }

    private static boolean dropped(Object source, Object value) {
        return value == null || source instanceof List<?> before && value instanceof List<?> after
                && after.size() < before.stream().filter(Objects::nonNull).count();
    }

    /** 브로커는 가림 규칙이 바꾸는 값을 버리므로 같은 규칙으로 먼저 거릅니다. */
    private static boolean safePublicString(String text) {
        return text.codePointCount(0, text.length()) <= 256 && !CONTROL.matcher(text).find()
                && TcAiTextMasker.mask(text).equals(text);
    }

    private static boolean safeRef(String ref) {
        return CANONICAL_ROW.matcher(ref).matches() || TcAiTextMasker.mask(ref).equals(ref);
    }
}
