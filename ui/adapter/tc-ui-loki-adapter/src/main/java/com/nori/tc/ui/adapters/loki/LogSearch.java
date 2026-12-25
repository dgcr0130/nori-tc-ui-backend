package com.nori.tc.ui.adapters.loki;

import com.nori.tc.ui.adapters.loki.LokiLogFormat.Trace;
import com.nori.tc.ui.core.ai.TcAiTextMasker;
import com.nori.tc.ui.core.ai.source.TcAiLogPort.Entry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 낱말이 모두 든 로그를 찾는 조건입니다.
 *
 * <p>저장소는 한 줄씩만 거르므로 앱 이름·스레드 이름·줄 앞의 시각에 걸린 줄도 줍니다. 그래서 저장소의 조건은 찾을 줄을
 * 빠짐없이 담기만 하고, 맞는 로그인지는 예외 줄까지 붙인 항목에서 {@link #matches}가 정합니다.</p>
 */
final class LogSearch {
    private static final Set<String> ERROR_LEVELS = Set.of("WARN", "ERROR");

    private record Found(Entry entry, LokiLine line, Trace trace) {}

    @FunctionalInterface
    private interface Subject {
        boolean test(Found found);
    }

    private final List<Pattern> words;
    private final Function<String, String> subjectFilter;
    private final Subject subject;
    /** 이 가운데 하나라도 든 예외 줄은 머리 줄까지 모아야 맞는지 알 수 있습니다. */
    private final String anyInTrace;

    private LogSearch(final List<String> words, final Function<String, String> subjectFilter, final Subject subject,
                      final Stream<String> subjectInTrace) {
        this.words = words.stream().map(LogSearch::ignoringCase).map(Pattern::compile).toList();
        this.subjectFilter = subjectFilter;
        this.subject = subject;
        this.anyInTrace = Stream.concat(this.words.stream().map(Pattern::pattern), subjectInTrace).collect(Collectors.joining("|"));
    }

    static LogSearch errors(final List<String> words) {
        return new LogSearch(words, LokiLogFormat::errorFilter,
                found -> found.entry().level() != null && ERROR_LEVELS.contains(found.entry().level()), Stream.empty());
    }

    static LogSearch service(final List<String> words) {
        return new LogSearch(words, LokiLogFormat::serviceFilter, found -> true, Stream.empty());
    }

    /** 설비 ID는 머리 줄과 예외 줄 어느 쪽에 있어도 됩니다. */
    static LogSearch equipment(final String eqpId, final List<String> words) {
        String expression = LokiLogFormat.equipmentExpression(eqpId);
        var id = Pattern.compile(expression);
        return new LogSearch(words, service -> LokiLogFormat.equipmentFilter(eqpId), found -> id.matcher(found.line().text()).find()
                || found.trace() != null && found.trace().lines().stream().anyMatch(line -> id.matcher(line.text()).find()),
                Stream.of(expression));
    }

    /** 예외 줄 없이도 맞는 줄을 모두 담는 저장소 조건입니다. */
    String lineFilter(final String service) {
        return (subjectFilter.apply(service) + " " + words.stream().map(word -> LokiLogFormat.matches(word.pattern()))
                .collect(Collectors.joining(" "))).strip();
    }

    /** 예외 줄이 있어야 맞는 로그의 예외 줄을 모두 담는 저장소 조건입니다. */
    String traceFilter() {
        return LokiLogFormat.shownTraceFilter() + " " + LokiLogFormat.matches(anyInTrace);
    }

    boolean matches(final String service, final LokiLine line, final Trace trace) {
        // 줄마다 부르므로 값싼 확인부터 합니다. 원문에 없는 낱말은 항목에도 없습니다.
        var lines = new ArrayList<>(List.of(line));
        if (trace != null) lines.addAll(trace.lines());
        if (!words.stream().allMatch(word -> lines.stream().anyMatch(part -> word.matcher(part.text()).find()))) return false;
        var entry = LokiLogFormat.entry(service, line, trace);
        if (!subject.test(new Found(entry, line, trace))) return false;
        var names = Stream.of(entry.logger(), entry.traceId(), entry.eventCode(), entry.exceptionType())
                .filter(value -> value != null).toList();
        // 가려서 보여 주지 않는 글자가 있는지를 검색으로 알아낼 수 없게 합니다.
        String shown = TcAiTextMasker.maskWhole(entry.message());
        return words.stream().allMatch(word -> names.stream().anyMatch(name -> word.matcher(name).find())
                || word.matcher(entry.message()).find() && word.matcher(shown).find());
    }

    /** 저장소의 정규식(RE2)과 Java 정규식 양쪽에서 같은 뜻입니다. */
    private static String ignoringCase(final String word) {
        return "(?i:" + LokiLogFormat.literal(word) + ")";
    }
}
