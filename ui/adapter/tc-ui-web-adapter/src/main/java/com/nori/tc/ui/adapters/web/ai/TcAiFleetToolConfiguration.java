package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.ai.source.TcAiFleetPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 설비 전체 현황 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiFleetToolConfiguration {
    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiFleetPort> fleet;

    public TcAiFleetToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiFleetPort> fleet) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.fleet = fleet;
    }

    @Bean
    public AiToolRegistration tcAiEqpOverview() {
        return registrar.registered(TcAiPublicTool.OVERVIEW, call -> TcAiToolResults.fromSource(call, fleet,
                port -> port.overview((String) call.arguments().get("scope"), call.deadline()), TcAiFleetToolConfiguration::item));
    }

    private static AiToolItem item(final TcAiFleetPort.Entry entry) {
        return switch (entry) {
            case TcAiFleetPort.Summary summary -> TcAiToolResults.item(summary.ref(),
                    Map.of("total", Map.of("count", summary.count(), "lineCodes", summary.lineCodes())), null);
            case TcAiFleetPort.Group group -> {
                var values = new LinkedHashMap<String, Object>();
                values.put("state", group.state());
                values.put("count", group.count());
                values.put("eqpIds", group.eqpIds());
                yield TcAiToolResults.item(group.ref(), Map.of(group.grouping().field(), values), null);
            }
        };
    }
}
