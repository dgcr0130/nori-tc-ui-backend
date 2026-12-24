package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.ai.TcAiRedisFacts;
import com.nori.tc.ui.core.ai.TcAiRedisFacts.ReadResult;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 통신 로그와 DLQ 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiMessageToolConfiguration {
    private final TcAiReadService reads;
    private final TcAiToolRegistrar registrar;

    public TcAiMessageToolConfiguration(final TcAiReadService reads, final TcAiApprovalPort approvals) {
        this.reads = reads;
        this.registrar = new TcAiToolRegistrar(approvals);
    }

    @Bean
    public AiToolRegistration tcAiDlqList() {
        return registrar.registered(TcAiPublicTool.DLQ,
                call -> TcAiToolPeriod.optional(call, period -> dlq(call, period)));
    }

    @Bean
    public AiToolRegistration tcAiCommLogsSearch() {
        return registrar.registered(TcAiPublicTool.COMM_LOG,
                call -> TcAiToolPeriod.required(call, period -> commLogs(call, period)));
    }

    private AiToolResult dlq(final AiToolCall call, final TcAiToolPeriod period) {
        var facts = reads.readDlq((String) call.arguments().get("eqp"), period.from(), period.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        return result(call, facts, List.of(), List.of(), fact -> TcAiToolValues.timedItem(fact.publicRef(),
                TcAiToolValues.DLQ_TITLE, conditions, TcAiToolValues.dlq(fact), fact.time()));
    }

    private AiToolResult commLogs(final AiToolCall call, final TcAiToolPeriod period) {
        var facts = reads.readCommLogs((String) call.arguments().get("eqp"), period.from(), period.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        boolean unverified = facts.missingFields().contains(TcAiRedisFacts.COMPLETENESS);
        return result(call, facts, unverified ? List.of(AiToolResult.Warning.RETENTION_UNVERIFIED) : List.of(),
                unverified ? List.of(new AiToolResult.TimeRange(period.from(), period.to())) : List.of(),
                fact -> TcAiToolValues.timedItem(fact.publicRef(), TcAiToolValues.COMM_LOG_TITLE, conditions,
                        TcAiToolValues.commLog(fact), fact.time()));
    }

    private static <T> AiToolResult result(final AiToolCall call, final ReadResult<T> facts,
            final List<AiToolResult.Warning> warnings, final List<AiToolResult.TimeRange> unverified,
            final Function<T, AiToolItem> item) {
        var items = new ArrayList<AiToolItem>();
        if (facts.total() != null) {
            items.add(TcAiToolResults.summary(facts.total().count(), facts.total().first(), facts.total().last()));
        }
        facts.items().stream().map(item).forEach(items::add);
        var missing = facts.missingRanges().stream()
                .map(range -> new AiToolResult.TimeRange(range.from(), range.to())).toList();
        return TcAiToolResults.beforeDeadline(call, new AiToolResult(AiToolResult.Status.valueOf(facts.status().name()),
                items, facts.missingFields(), warnings, new AiToolResult.RetentionMeta(missing, unverified)));
    }
}
