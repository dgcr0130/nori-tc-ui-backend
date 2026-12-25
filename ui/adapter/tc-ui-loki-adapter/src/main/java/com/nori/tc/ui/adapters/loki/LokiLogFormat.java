package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.core.ai.source.TcAiLogPort.Entry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * TC 서비스들의 로그 줄 형식과 그 형식을 고르는 조회 조건입니다.
 *
 * <p>서버 줄은 {@code 시각 [레벨] [추적 ID] 본문 [앱 - 로거] [PROCESSED=스레드]}이고 예외는 그 뒤에 줄마다 따로 저장됩니다.
 * 화면 서버는 nginx 접근 로그입니다. 줄 앞의 시각은 현지 시각이라 쓰지 않습니다.</p>
 */
final class LokiLogFormat {
    static final String FRONT = "tc-ui-front";

    // 아래 조각은 저장소의 정규식(RE2)과 Java 정규식 양쪽에서 같은 뜻입니다.
    private static final String TIME = "[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}";
    private static final String HEAD = TIME + " \\[[A-Z]+ *\\] \\[";
    private static final String ACCESS = "[^ ]+ - [^\\[]*\\[[^\\]]*\\] \"";
    private static final String EXCEPTION_NAME = "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.){1,30}[A-Z][A-Za-z0-9_$]*(?:: |:?\\s*$)";
    private static final String CAUSED_BY = "Caused by: ";
    private static final String NORI_FRAME = "\\tat com\\.nori\\.";

    private static final Pattern HEAD_LINE = Pattern.compile("^" + TIME + " \\[([A-Z]+) *\\] \\[([^\\]]*)\\] (.*)$", Pattern.DOTALL);
    private static final Pattern BODY = Pattern.compile("^(.*) \\[[^\\[\\]]+ - (\\S+)\\] \\[PROCESSED=.*\\]$", Pattern.DOTALL);
    /** 조각마다 영문자로 시작해야 합니다. 숫자로 시작하는 조각이 있으면 ETC_004 같은 설비 ID입니다. */
    private static final Pattern EVENT_CODE = Pattern.compile("^[A-Z][A-Z0-9]*+(?:_[A-Z][A-Z0-9]*+)++(?![A-Za-z0-9_])");
    private static final Pattern ACCESS_STATUS = Pattern.compile("^" + ACCESS + "[^\"]*\" ([0-9]{3}) ");
    private static final Pattern SHOWN_TRACE = Pattern.compile("^(?:" + EXCEPTION_NAME + "|" + CAUSED_BY + "|" + NORI_FRAME + ")");
    private static final Pattern OTHER_TRACE = Pattern.compile(
            "^\\s+(?:at [^\\s(]+\\(|\\.\\.\\. [0-9]+ |Suppressed: |Caused by: )");
    private static final int MAX_FRAMES = 5;

    private LokiLogFormat() {}

    /** 경고와 오류 줄만 고릅니다. 화면 서버는 응답 코드 400 이상입니다. */
    static String errorFilter(final String service) {
        return service.equals(FRONT)
                ? matches("^" + ACCESS + "[^\"]*\" [4-9][0-9]{2} ")
                : matches("^" + TIME + " \\[(?:WARN|ERROR) *\\] \\[");
    }

    /**
     * 모든 줄입니다. 화면 서버에서만 상태 확인이 만든 접근 로그를 뺍니다. 업무와 무관하게 몇 초마다 쌓여 실제 줄을 밀어냅니다.
     */
    static String serviceFilter(final String service) {
        return service.equals(FRONT) ? "!= \"kube-probe\" != \"/actuator/health\"" : "";
    }

    /** 머리 줄에 붙일 예외 줄과, 예외가 어느 줄의 것인지 가를 모든 레벨의 머리 줄입니다. */
    static String traceFilter() {
        return matches("^(?:" + HEAD + "|" + EXCEPTION_NAME + "|" + CAUSED_BY + "|" + NORI_FRAME + ")");
    }

    /** 머리 줄에 붙일 예외 줄입니다. */
    static String shownTraceFilter() {
        return matches(SHOWN_TRACE.pattern());
    }

    /** 설비 ID가 온전한 낱말로 든 줄입니다. */
    static String equipmentFilter(final String eqpId) {
        return "|= " + quote(eqpId) + " " + matches(equipmentExpression(eqpId));
    }

    /**
     * 온전한 낱말로 든 설비 ID입니다. 영문·숫자·밑줄이 이어지면 다른 ID입니다.
     * 한글은 조사가 바로 붙으므로 ID의 그쪽 끝도 한글 같은 글자일 때만 이어진 낱말로 봅니다.
     */
    static String equipmentExpression(final String eqpId) {
        return "(?:^|[^" + wordClass(eqpId.codePointAt(0)) + "])" + literal(eqpId)
                + "(?:[^" + wordClass(eqpId.codePointBefore(eqpId.length())) + "]|$)";
    }

    private static String wordClass(final int edge) {
        return "A-Za-z0-9_" + (edge > 127 && Character.isLetter(edge) ? "\\p{L}" : "");
    }

    static String literal(final String text) {
        return text.replaceAll("[\\\\.+*?()|\\[\\]{}^$]", "\\\\$0");
    }

    static String matches(final String regex) {
        return "|~ " + quote(regex);
    }

    /** LogQL 큰따옴표 문자열입니다. */
    static String quote(final String text) {
        var quoted = new StringBuilder("\"");
        for (char value : text.toCharArray()) {
            if (value == '"' || value == '\\') quoted.append('\\').append(value);
            else if (value < 0x20 || value == 0x7f) quoted.append(String.format("\\u%04x", (int) value));
            else quoted.append(value);
        }
        return quoted.append('"').toString();
    }

    static boolean isHead(final LokiLine line) {
        return HEAD_LINE.matcher(line.text()).lookingAt();
    }

    /** 독립된 줄이 아니라 앞선 머리 줄에 딸린 예외 줄입니다. */
    static boolean isTrace(final LokiLine line) {
        return SHOWN_TRACE.matcher(line.text()).lookingAt() || OTHER_TRACE.matcher(line.text()).lookingAt();
    }

    /** 머리 줄 하나에 붙는 예외 줄입니다. */
    static final class Trace {
        private final long head;
        private final List<LokiLine> lines = new ArrayList<>();
        private int frames;
        private String type;

        private Trace(final long head) { this.head = head; }

        List<LokiLine> lines() { return lines; }

        private void add(final LokiLine line) {
            String text = line.text();
            if (text.startsWith("\t")) {
                if (++frames <= MAX_FRAMES) lines.add(line);
                return;
            }
            lines.add(line);
            // 마지막 Caused by가 가장 안쪽 원인입니다.
            boolean causedBy = text.startsWith(CAUSED_BY);
            if (causedBy || type == null) type = text.substring(causedBy ? CAUSED_BY.length() : 0).split("[:\\s]", 2)[0];
        }
    }

    /**
     * 한 서비스의 최신순 줄에서 머리 줄마다 같은 pod의 다음 머리 줄 전까지 이어진 예외 줄을 모읍니다.
     * 사이에 읽지 못한 구간이 있으면 그 안에 다른 머리 줄이 있을 수 있으므로 붙이지 않습니다.
     */
    static Map<LokiLine, Trace> traces(final List<LokiLine> newestFirst, final List<LokiScan.Gap> gaps) {
        var traces = new HashMap<LokiLine, Trace>();
        var currentByPod = new HashMap<String, Trace>();
        for (var line : newestFirst.reversed()) {
            if (isHead(line)) {
                var trace = new Trace(line.nanos());
                traces.put(line, trace);
                currentByPod.put(line.pod(), trace);
            } else if (SHOWN_TRACE.matcher(line.text()).lookingAt()) {
                // 머리 줄이 읽은 구간보다 앞이면 그 사건은 구간 밖의 것입니다.
                var current = currentByPod.get(line.pod());
                if (current != null && gaps.stream().noneMatch(gap -> gap.to() > current.head && gap.from() <= line.nanos())) {
                    current.add(line);
                }
            }
        }
        return traces;
    }

    static Entry entry(final String service, final LokiLine line, final Trace trace) {
        String level = null;
        String logger = null;
        String eventCode = null;
        String traceId = null;
        String message = line.text();
        var head = HEAD_LINE.matcher(line.text());
        if (service.equals(FRONT)) {
            var access = ACCESS_STATUS.matcher(line.text());
            int status = access.lookingAt() ? Integer.parseInt(access.group(1)) : 0;
            level = status >= 500 ? "ERROR" : status >= 400 ? "WARN" : null;
        } else if (head.matches()) {
            level = head.group(1);
            traceId = head.group(2).isBlank() ? null : head.group(2);
            var body = BODY.matcher(head.group(3));
            boolean closed = body.matches();
            message = closed ? body.group(1) : head.group(3);
            logger = closed ? body.group(2) : null;
            var code = EVENT_CODE.matcher(message);
            eventCode = code.lookingAt() ? code.group() : null;
        }
        String exceptionType = null;
        if (trace != null) {
            exceptionType = trace.type;
            for (var added : trace.lines) message += "\n" + added.text();
        }
        return new Entry("log:" + service + ":" + line.nanos() + ":" + fingerprint(line), line.time(), service, level, logger,
                eventCode, exceptionType, traceId, message);
    }

    private static String fingerprint(final LokiLine line) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((line.pod() + "\n" + line.text()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256을 쓸 수 없습니다.", impossible);
        }
    }
}
