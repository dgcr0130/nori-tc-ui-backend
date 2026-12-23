package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 배포 이력 도구를 등록합니다. 원천이 아직 연결되지 않아 원천 이용 불가로 답합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiDeployToolConfiguration {
    private final TcAiToolRegistrar registrar;

    public TcAiDeployToolConfiguration(final TcAiApprovalPort approvals) {
        this.registrar = new TcAiToolRegistrar(approvals);
    }

    @Bean
    public AiToolRegistration tcAiDeployHistory() {
        return registrar.registered(TcAiPublicTool.DEPLOYS, call -> TcAiToolResults.unavailable());
    }
}
