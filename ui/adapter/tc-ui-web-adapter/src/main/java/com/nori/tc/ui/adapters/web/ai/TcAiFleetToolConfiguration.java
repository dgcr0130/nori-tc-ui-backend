package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 설비 전체 현황 도구를 등록합니다. 원천이 아직 연결되지 않아 원천 이용 불가로 답합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiFleetToolConfiguration {
    private final TcAiToolRegistrar registrar;

    public TcAiFleetToolConfiguration(final TcAiApprovalPort approvals) {
        this.registrar = new TcAiToolRegistrar(approvals);
    }

    @Bean
    public AiToolRegistration tcAiEqpOverview() {
        return registrar.registered(TcAiPublicTool.OVERVIEW, call -> TcAiToolResults.unavailable());
    }
}
