package com.nori.tc.ui.adapters.tempo;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import tools.jackson.databind.JsonNode;

/** 추적 저장소 응답의 형식을 검증하고 필요한 값만 꺼냅니다. */
final class TempoTraceFormat {
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-f]{1,32}");
    private static final Pattern SPAN_ID = Pattern.compile("[0-9a-f]{16}");
    private static final int SPAN_ID_BYTES = 8;

    private TempoTraceFormat() {}

    record RawSpan(String spanId, String parentSpanId, String service, String operation, long startNanos, long durationNanos,
                   String status, String errorMessage) {}

    /** @param foreign 허용하지 않은 서비스의 구간을 버렸는지 */
    record Trace(List<RawSpan> spans, boolean foreign) {}

    /**
     * 검색에 걸린 추적 하나입니다.
     *
     * @param statuses 함께 받은 구간들의 상태
     * @param everySpan 조건에 맞은 구간의 상태를 모두 받았는지
     */
    record Hit(String traceId, String service, String operation, Instant startedAt, long durationMs, Set<String> statuses,
               boolean everySpan) {}

    /** 저장소는 앞의 0을 뺀 추적 ID를 주기도 합니다. */
    static String traceId(final String id) {
        if (!TRACE_ID.matcher(id).matches()) throw new IllegalArgumentException("추적 ID 형식이 다릅니다.");
        return "0".repeat(32 - id.length()) + id;
    }

    static Instant instant(final long nanos) {
        return Instant.ofEpochSecond(0, nanos);
    }

    static Trace trace(final JsonNode root, final Set<String> allowed) {
        var spans = new LinkedHashSet<RawSpan>();
        boolean foreign = false;
        for (var batch : array(root, "batches")) {
            String service = attribute(batch.path("resource"), "service.name");
            for (var scope : array(batch, "scopeSpans")) {
                for (var span : array(scope, "spans")) {
                    if (service != null && allowed.contains(service)) spans.add(span(span, service));
                    else foreign = true;
                }
            }
        }
        return new Trace(List.copyOf(spans), foreign);
    }

    static List<Hit> hits(final JsonNode root) {
        var hits = new ArrayList<Hit>();
        for (var trace : array(root, "traces")) {
            final String id;
            try { id = traceId(trace.path("traceID").asString("")); }
            catch (IllegalArgumentException broken) { throw TempoReadException.malformed("추적 ID가 다릅니다.", broken); }
            var duration = trace.path("durationMs");
            // 1ms가 안 되면 저장소가 값을 뺍니다.
            if (!duration.isMissingNode() && !duration.isIntegralNumber()) throw TempoReadException.malformed("걸린 시간이 다릅니다.", null);
            var statuses = new HashSet<String>();
            int known = 0;
            for (var span : trace.path("spanSet").path("spans")) {
                String status = attribute(span, "status");
                if (status == null) continue;
                statuses.add(status);
                known++;
            }
            hits.add(new Hit(id, text(trace, "rootServiceName"), text(trace, "rootTraceName"), instant(nanos(trace, "startTimeUnixNano")),
                    duration.asLong(0), statuses, known > 0 && known == trace.path("spanSet").path("matched").asInt(0)));
        }
        return hits;
    }

    private static RawSpan span(final JsonNode span, final String service) {
        long start = nanos(span, "startTimeUnixNano");
        long end = nanos(span, "endTimeUnixNano");
        if (end < start) throw TempoReadException.malformed("구간의 끝이 시작보다 앞섭니다.", null);
        String id = spanId(span, "spanId");
        if (id == null) throw TempoReadException.malformed("구간 ID가 없습니다.", null);
        String status = switch (span.path("status").path("code").asString("STATUS_CODE_UNSET")) {
            case "STATUS_CODE_UNSET" -> "UNSET";
            case "STATUS_CODE_OK" -> "OK";
            case "STATUS_CODE_ERROR" -> "ERROR";
            default -> throw TempoReadException.malformed("구간 상태가 다릅니다.", null);
        };
        return new RawSpan(id, spanId(span, "parentSpanId"), service, text(span, "name"), start, end - start, status, errorMessage(span));
    }

    /** 상태 메시지와 예외 이벤트의 이름·메시지를 줄로 잇습니다. */
    private static String errorMessage(final JsonNode span) {
        var lines = new LinkedHashSet<String>();
        String message = text(span.path("status"), "message");
        if (message != null) lines.add(message);
        for (var event : span.path("events")) {
            if (!"exception".equals(text(event, "name"))) continue;
            String line = Stream.of("exception.type", "exception.message").map(key -> attribute(event, key))
                    .filter(Objects::nonNull).collect(Collectors.joining(": "));
            if (!line.isEmpty()) lines.add(line);
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    /** 구간 ID는 16진수나 base64로 옵니다. 길이가 달라 서로 헷갈리지 않습니다. */
    private static String spanId(final JsonNode span, final String name) {
        String id = text(span, name);
        if (id == null || SPAN_ID.matcher(id).matches()) return id;
        final byte[] bytes;
        try { bytes = Base64.getDecoder().decode(id); }
        catch (IllegalArgumentException broken) { throw TempoReadException.malformed("구간 ID가 다릅니다.", broken); }
        if (bytes.length != SPAN_ID_BYTES) throw TempoReadException.malformed("구간 ID가 다릅니다.", null);
        return HexFormat.of().formatHex(bytes);
    }

    private static String attribute(final JsonNode owner, final String key) {
        for (var attribute : owner.path("attributes")) {
            if (key.equals(attribute.path("key").asString(""))) return text(attribute.path("value"), "stringValue");
        }
        return null;
    }

    /** 없거나 비어 있으면 null입니다. */
    private static String text(final JsonNode owner, final String name) {
        var value = owner.path(name);
        return value.isString() && !value.asString().isEmpty() ? value.asString() : null;
    }

    private static long nanos(final JsonNode owner, final String name) {
        try { return Long.parseLong(owner.path(name).asString("")); }
        catch (NumberFormatException broken) { throw TempoReadException.malformed("시각이 다릅니다.", broken); }
    }

    private static JsonNode array(final JsonNode owner, final String name) {
        var values = owner.path(name);
        if (!values.isArray()) throw TempoReadException.malformed(name + " 목록이 없습니다.", null);
        return values;
    }
}
