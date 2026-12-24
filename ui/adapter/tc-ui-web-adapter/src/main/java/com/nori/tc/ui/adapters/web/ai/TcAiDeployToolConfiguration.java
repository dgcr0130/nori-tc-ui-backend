package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.ai.source.TcAiDeployPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 배포 이력 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiDeployToolConfiguration {
    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiDeployPort> deploys;

    public TcAiDeployToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiDeployPort> deploys) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.deploys = deploys;
    }

    @Bean
    public AiToolRegistration tcAiDeployHistory() {
        return registrar.registered(TcAiPublicTool.DEPLOYS, call -> TcAiToolPeriod.required(call, period -> {
            String scope = (String) call.arguments().get("scope");
            return TcAiToolResults.fromSource(call, deploys,
                    port -> port.history(scope.equals(TcAiPublicTool.ALL) ? null : scope,
                            period.from(), period.to(), call.deadline()), TcAiDeployToolConfiguration::item);
        }));
    }

    private static AiToolItem item(final TcAiDeployPort.Entry entry) {
        return switch (entry) {
            case TcAiDeployPort.Deploy deploy -> deploy(deploy);
            case TcAiDeployPort.Target target -> target(target);
        };
    }

    private static AiToolItem deploy(final TcAiDeployPort.Deploy deploy) {
        var values = new LinkedHashMap<String, Object>();
        values.put("deployKey", deploy.deployKey());
        values.put("deployName", deploy.deployName());
        values.put("deployStatus", deploy.deployStatus());
        values.put("startedAt", text(deploy.startedAt()));
        values.put("finishedAt", text(deploy.finishedAt()));
        values.put("modelName", deploy.modelName());
        values.put("modelVersion", deploy.modelVersion());
        values.put("businessJarName", deploy.businessJarName());
        values.put("targets", Map.of("total", deploy.totalTargets(), "completed", deploy.completedTargets(),
                "failed", deploy.failedTargets()));
        return TcAiToolResults.item(deploy.ref(), values, deploy.createdAt());
    }

    private static AiToolItem target(final TcAiDeployPort.Target target) {
        var result = new LinkedHashMap<String, Object>();
        result.put("eqpId", target.eqpId());
        result.put("status", target.status());
        result.put("errorCode", target.errorCode());
        result.put("errorMessage", target.errorMessage());
        var values = new LinkedHashMap<String, Object>();
        values.put("deployKey", target.deployKey());
        values.put("deployName", target.deployName());
        values.put("target", result);
        return TcAiToolResults.item(target.ref(), values, target.createdAt());
    }

    private static String text(final Instant time) {
        return time == null ? null : time.toString();
    }
}
