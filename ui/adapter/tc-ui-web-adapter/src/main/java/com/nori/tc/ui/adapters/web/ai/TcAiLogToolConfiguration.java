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
import java.util.function.BiFunction;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 서비스 로그 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiLogToolConfiguration {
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
