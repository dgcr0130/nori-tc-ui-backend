package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.List;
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
                call -> TcAiToolResults.withoutReasons(TcAiToolPeriod.optional(call, period -> dlq(call, period))));
    }

    @Bean
    public AiToolRegistration tcAiCommLogsSearch() {
        return registrar.registered(TcAiPublicTool.COMM_LOG,
                call -> TcAiToolResults.withoutReasons(TcAiToolPeriod.required(call, period -> commLogs(call, period))));
    }

    private AiToolResult dlq(final AiToolCall call, final TcAiToolPeriod period) {
        var facts = reads.readDlq((String) call.arguments().get("eqp"), period.from(), period.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        var items = facts.items().stream().filter(fact -> fact.publicRef() != null)
                .map(fact -> TcAiToolValues.timedItem(fact.publicRef(), TcAiToolValues.DLQ_TITLE, conditions, TcAiToolValues.dlq(fact), fact.time())).toList();
        return TcAiToolResults.beforeDeadline(call, TcAiToolResults.of(AiToolResult.Status.valueOf(facts.status().name()),
                items, facts.missingFields()));
    }

    private AiToolResult commLogs(final AiToolCall call, final TcAiToolPeriod period) {
        var facts = reads.readCommLogs((String) call.arguments().get("eqp"), period.from(), period.to(), call.deadline());
        var conditions = TcAiToolValues.conditions(call.arguments());
        var items = facts.items().stream().filter(fact -> fact.publicRef() != null)
                .map(fact -> TcAiToolValues.timedItem(fact.publicRef(), TcAiToolValues.COMM_LOG_TITLE, conditions, TcAiToolValues.commLog(fact), fact.time())).toList();
        var status = AiToolResult.Status.valueOf(facts.status().name());
        var result = status == AiToolResult.Status.PARTIAL
                ? new AiToolResult(status, items, facts.missingFields(),
                        List.of(AiToolResult.Warning.RETENTION_UNVERIFIED),
                        new AiToolResult.RetentionMeta(List.of(),
                                List.of(new AiToolResult.TimeRange(period.from(), period.to()))))
                : TcAiToolResults.of(status, items, facts.missingFields());
        return TcAiToolResults.beforeDeadline(call, result);
    }
}
