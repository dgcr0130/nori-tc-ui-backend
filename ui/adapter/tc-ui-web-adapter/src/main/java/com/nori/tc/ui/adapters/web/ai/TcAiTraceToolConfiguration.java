package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.ai.source.TcAiTracePort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 분산 추적 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiTraceToolConfiguration {
    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiTracePort> traces;

    public TcAiTraceToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiTracePort> traces) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.traces = traces;
    }

    @Bean
    public AiToolRegistration tcAiTraceRead() {
        return registrar.registered(TcAiPublicTool.TRACE_READ, call -> TcAiToolResults.fromSource(call, traces,
                port -> port.read((String) call.arguments().get("trace"), call.deadline()), TcAiTraceToolConfiguration::span));
    }

    @Bean
    public AiToolRegistration tcAiTraceSearch() {
        return registrar.registered(TcAiPublicTool.TRACE_SEARCH, call -> TcAiToolPeriod.required(call,
                period -> TcAiToolResults.fromSource(call, traces,
                        port -> port.search(TcAiPublicTool.services((String) call.arguments().get("service")),
                                period.from(), period.to(), call.deadline()), TcAiTraceToolConfiguration::summary)));
    }

    private static AiToolItem span(final TcAiTracePort.Span span) {
        var values = new LinkedHashMap<String, Object>();
        values.put("spanId", span.spanId());
        values.put("parentSpanId", span.parentSpanId());
        values.put("service", span.service());
        values.put("operation", span.operation());
        values.put("durationMs", span.durationMs());
        values.put("status", span.status());
        values.put("errorMessage", span.errorMessage());
        return TcAiToolResults.item(span.ref(), values, span.startedAt());
    }

    private static AiToolItem summary(final TcAiTracePort.Summary trace) {
        var values = new LinkedHashMap<String, Object>();
        values.put("traceId", trace.traceId());
        values.put("service", trace.service());
        values.put("operation", trace.operation());
        values.put("durationMs", trace.durationMs());
        values.put("status", trace.status());
        return TcAiToolResults.item(trace.ref(), values, trace.startedAt());
    }
}
