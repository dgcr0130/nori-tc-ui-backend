package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.source.TcAiLogPort;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 서비스 로그 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiLogToolConfiguration {
    private static final int MAX_WORDS = 3;
    private static final int MIN_WORD_LENGTH = 2;
    private static final int MAX_WORD_LENGTH = 64;
    /** 앞뒤에 공백이 있거나 제어 문자가 든 낱말입니다. */
    private static final Pattern BAD_WORD = Pattern.compile("^[\\s\\p{Z}]|[\\s\\p{Z}]$|\\p{Cc}");

    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiLogPort> logs;

    public TcAiLogToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiLogPort> logs) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.logs = logs;
    }

    @Bean
    public AiToolRegistration tcAiLogErrors() {
        return registrar.registered(TcAiPublicTool.LOG_ERRORS, call -> read(call, (port, period) ->
                port.errors(TcAiPublicTool.services((String) call.arguments().get("service")),
                        period.from(), period.to(), call.deadline())));
    }

    @Bean
    public AiToolRegistration tcAiLogService() {
        return registrar.registered(TcAiPublicTool.LOG_SERVICE, call -> read(call, (port, period) ->
                port.service(TcAiPublicTool.services((String) call.arguments().get("service")),
                        period.from(), period.to(), call.deadline())));
    }

    @Bean
    public AiToolRegistration tcAiLogEquipment() {
        return registrar.registered(TcAiPublicTool.LOG_EQUIPMENT, call -> read(call, (port, period) ->
                port.equipment((String) call.arguments().get("eqp"),
                        period.from(), period.to(), call.deadline())));
    }

    @Bean
    public AiToolRegistration tcAiLogSearchErrors() {
        return registrar.registered(TcAiPublicTool.LOG_SEARCH_ERRORS, call -> search(call, (port, words, period) ->
                port.searchErrors(TcAiPublicTool.services((String) call.arguments().get("service")), words,
                        period.from(), period.to(), call.deadline())));
    }

    @Bean
    public AiToolRegistration tcAiLogSearchService() {
        return registrar.registered(TcAiPublicTool.LOG_SEARCH_SERVICE, call -> search(call, (port, words, period) ->
                port.searchService(TcAiPublicTool.services((String) call.arguments().get("service")), words,
                        period.from(), period.to(), call.deadline())));
    }

    @Bean
    public AiToolRegistration tcAiLogSearchEquipment() {
        return registrar.registered(TcAiPublicTool.LOG_SEARCH_EQUIPMENT, call -> search(call, (port, words, period) ->
                port.searchEquipment((String) call.arguments().get("eqp"), words,
                        period.from(), period.to(), call.deadline())));
    }

    @FunctionalInterface
    private interface WordSearch {
        TcAiSourceResult<TcAiLogPort.Entry> read(TcAiLogPort port, List<String> words, TcAiToolPeriod period);
    }

    /** 낱말이 잘못됐으면 읽지 않고 입력 오류로 답합니다. */
    private AiToolResult search(final AiToolCall call, final WordSearch source) {
        if (!(call.arguments().get("text") instanceof String text)) return TcAiToolResults.invalidInput();
        var words = List.of(text.split("\n", -1));
        if (words.size() > MAX_WORDS || !words.stream().allMatch(TcAiLogToolConfiguration::validWord)) {
            return TcAiToolResults.invalidInput();
        }
        return read(call, (port, period) -> source.read(port, words, period));
    }

    private static boolean validWord(final String word) {
        int length = word.codePointCount(0, word.length());
        return length >= MIN_WORD_LENGTH && length <= MAX_WORD_LENGTH && !BAD_WORD.matcher(word).find();
    }

    private AiToolResult read(final AiToolCall call,
            final BiFunction<TcAiLogPort, TcAiToolPeriod, TcAiSourceResult<TcAiLogPort.Entry>> source) {
        return TcAiToolPeriod.required(call, period -> TcAiToolResults.fromSource(call, logs,
                port -> source.apply(port, period), TcAiLogToolConfiguration::item));
    }

    private static AiToolItem item(final TcAiLogPort.Entry entry) {
        var values = new LinkedHashMap<String, Object>();
        values.put("service", entry.service());
        values.put("level", entry.level());
        values.put("logger", entry.logger());
        values.put("eventCode", entry.eventCode());
        values.put("exceptionType", entry.exceptionType());
        values.put("traceId", entry.traceId());
        values.put("message", entry.message());
        return TcAiToolResults.item(entry.ref(), values, entry.time());
    }
}
