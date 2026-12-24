package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.ai.source.TcAiRecoveryPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 설비 격리와 복구 작업 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiRecoveryToolConfiguration {
    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiRecoveryPort> recovery;

    public TcAiRecoveryToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiRecoveryPort> recovery) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.recovery = recovery;
    }

    @Bean
    public AiToolRegistration tcAiEqpQuarantine() {
        return registrar.registered(TcAiPublicTool.QUARANTINE, call -> TcAiToolResults.fromSource(call, recovery,
                port -> port.quarantines((String) call.arguments().get("scope"), call.deadline()),
                TcAiRecoveryToolConfiguration::quarantine));
    }

    @Bean
    public AiToolRegistration tcAiEqpRepairTasks() {
        return registrar.registered(TcAiPublicTool.REPAIR_TASKS, call -> TcAiToolResults.fromSource(call, recovery,
                port -> port.repairTasks((String) call.arguments().get("scope"), call.deadline()),
                TcAiRecoveryToolConfiguration::repairTask));
    }

    private static AiToolItem quarantine(final TcAiRecoveryPort.Quarantine quarantine) {
        var values = new LinkedHashMap<String, Object>();
        values.put("eqpId", quarantine.eqpId());
        values.put("reasonCode", quarantine.reasonCode());
        values.put("reasonMessage", quarantine.reasonMessage());
        return TcAiToolResults.item(quarantine.ref(), values, quarantine.quarantinedAt());
    }

    private static AiToolItem repairTask(final TcAiRecoveryPort.RepairTask task) {
        var values = new LinkedHashMap<String, Object>();
        values.put("taskId", task.taskId());
        values.put("eqpId", task.eqpId());
        values.put("commandType", task.commandType());
        values.put("repairAction", task.repairAction());
        values.put("errorCode", task.errorCode());
        values.put("errorMessage", task.errorMessage());
        return TcAiToolResults.item(task.ref(), values, task.createdAt());
    }
}
