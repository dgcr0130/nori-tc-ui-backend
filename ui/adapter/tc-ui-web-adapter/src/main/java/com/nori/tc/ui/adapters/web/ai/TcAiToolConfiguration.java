package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.eqp.EqpManagementSnapshot;
import com.nori.tc.ui.core.service.EqpManagementService;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiDocumentScope;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.service.ModelFlowQueryService;
import com.nori.tc.ui.adapters.web.simulator.LiveMapSimulatorRunFacade;
import org.springframework.beans.factory.ObjectProvider;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 설비·모델·본인 정보를 읽는 도구와 문서 구획을 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiToolConfiguration {
    private final TcAiReadService reads;
    private final TcAiToolRegistrar registrar;

    public TcAiToolConfiguration(final TcAiReadService reads, final TcAiApprovalPort approvals) {
        this.reads = reads;
        this.registrar = new TcAiToolRegistrar(approvals);
    }

    @Bean
    public AiToolRegistration tcAiOperationalSnapshot() {
        return registered(TcAiPublicTool.OPERATIONAL, this::snapshot);
    }

    @Bean
    public AiToolRegistration tcAiConnectionState() {
        return registered(TcAiPublicTool.CONNECTION, this::connection);
    }

    @Bean
    public AiToolRegistration tcAiModelRead() {
        return registered(TcAiPublicTool.MODEL, this::models);
    }

    @Bean
    public AiToolRegistration tcAiOwnPermissions(final UserPort users, final PermissionPort permissions,
            final ObjectProvider<com.nori.tc.ui.core.port.db.UiApiPermissionPort> catalog) {
        return registered(TcAiPublicTool.SELF,
                call -> TcAiContextTools.permissions(call, users, permissions, catalog.getIfAvailable()));
    }

    @Bean
    public AiToolRegistration tcAiModelFlows(final EqpQueryPort equipment, final ModelFlowQueryService flows,
            final TcAiApprovalPort approvals) {
        return AiToolRegistration.of(TcAiPublicTool.FLOWS.id(), TcAiToolRegistrar.contract(TcAiPublicTool.FLOWS),
                // 필드 차단은 조회 안에서 끝났으므로 안전 검사만 다른 도구와 같게 적용합니다.
                call -> TcAiToolRegistrar.project(TcAiContextTools.flows(call, equipment, flows, approvals),
                        new TcAiApprovalPort.PublicAccess(TcAiPublicTool.FLOWS.fields(), Set.of(), null), TcAiPublicTool.FLOWS));
    }

    @Bean
    public AiToolRegistration tcAiDemoScenarios(final ObjectProvider<LiveMapSimulatorRunFacade> simulator,
            final UserPort users, final PermissionPort permissions) {
        return registered(TcAiPublicTool.DEMO, call -> TcAiContextTools.demo(call, simulator.getIfAvailable(), users, permissions));
    }

    @Bean
    public AiDocumentScopeRegistration tcAiUserDocuments() {
        return document(TcAiDocumentScope.USER);
    }

    @Bean
    public AiDocumentScopeRegistration tcAiAdminDocuments() {
        return document(TcAiDocumentScope.ADMIN);
    }

    @Bean
    public AiToolRegistration tcAiEqpRegistration(final EqpManagementService management) {
        return registered(TcAiPublicTool.REGISTRATION, call -> registration(call, management));
    }

    @Bean
    public AiToolRegistration tcAiEqpParameters(final EqpManagementService management) {
        return registered(TcAiPublicTool.PARAMETERS, call -> detail(call, management, TcAiToolValues::parameters));
    }

    @Bean
    public AiToolRegistration tcAiEqpPorts(final EqpManagementService management) {
        return registered(TcAiPublicTool.PORTS, call -> detail(call, management, TcAiToolValues::ports));
    }

    private static AiDocumentScopeRegistration document(TcAiDocumentScope scope) {
        return new AiDocumentScopeRegistration(scope.id(), new AiToolContract(scope.input(), scope.output(), scope.permissions()));
    }

    private AiToolRegistration registered(TcAiPublicTool tool, Function<AiToolCall, AiToolResult> read) {
        return registrar.registered(tool, call -> TcAiToolResults.withoutReasons(read.apply(call)));
    }

    /** 계약은 설비 하나에 항목 하나입니다. */
    private AiToolResult registration(final AiToolCall call, final EqpManagementService management) {
        return detail(call, management, snapshot -> List.of(TcAiToolResults.item(snapshot.eqp().eqpId(),
                TcAiToolValues.registration(snapshot, reads.readRegistrationLine(snapshot.eqp())), null)));
    }

    /** 화면의 설비 관리 상세와 같은 자료를 읽습니다. 설비가 없거나 해당 행이 없으면 0건입니다. */
    private static AiToolResult detail(final AiToolCall call, final EqpManagementService management,
            final Function<EqpManagementSnapshot, List<AiToolItem>> read) {
        var items = management.getManageDetail((String) call.arguments().get("eqp")).map(read).orElseGet(List::of);
        return TcAiToolResults.of(items.isEmpty() ? AiToolResult.Status.EMPTY : AiToolResult.Status.SUCCESS, items, List.of());
    }

    private AiToolResult snapshot(final AiToolCall call) {
        String eqp = (String) call.arguments().get("eqp");
        var result = reads.readOperationalSnapshot(eqp);
        var items = result.snapshot() == null ? List.<AiToolItem>of() : List.of(TcAiToolValues.item(eqp,
                TcAiToolValues.SNAPSHOT_TITLE, TcAiToolValues.conditions(call.arguments()), snapshotValues(result.snapshot())));
        return TcAiToolResults.of(AiToolResult.Status.valueOf(result.status().name()), items, result.missingFields());
    }

    /** 계약의 진행 작업은 작업 ID 목록입니다. */
    private static Map<String, Object> snapshotValues(final TcAiReadService.OperationalSnapshot snapshot) {
        var values = TcAiToolValues.snapshot(snapshot);
        values.put("activeWorks", snapshot.activeWorks().stream().map(TcAiReadPort.Work::workId)
                .filter(Objects::nonNull).toList());
        return values;
    }

    private AiToolResult connection(final AiToolCall call) {
        if (Thread.currentThread().isInterrupted() || !Instant.now().isBefore(call.deadline())) {
            return TcAiToolResults.of(AiToolResult.Status.TIMEOUT, List.of(), List.of());
        }
        String eqp = (String) call.arguments().get("eqp");
        var connection = reads.readConnectionState(eqp);
        var items = connection.runtimeState() == null ? List.<AiToolItem>of()
                : List.of(TcAiToolValues.item(eqp, TcAiToolValues.CONNECTION_TITLE,
                        TcAiToolValues.conditions(call.arguments()), TcAiToolValues.connection(eqp, connection)));
        return TcAiToolResults.beforeDeadline(call, TcAiToolResults.of(AiToolResult.Status.valueOf(connection.status().name()), items,
                connection.missingFields()));
    }

    private AiToolResult models(final AiToolCall call) {
        var facts = reads.readModels((String) call.arguments().get("eqp"));
        var conditions = TcAiToolValues.conditions(call.arguments());
        List<AiToolItem> items = new ArrayList<>();
        for (var fact : facts) {
            var model = fact.model();
            String ref = Long.toString(model.modelVersionKey());
            items.add(TcAiToolValues.item(ref, TcAiToolValues.MODEL_TITLE, conditions, TcAiToolValues.model(model)));
            fact.parameters().forEach(row -> items.add(TcAiToolValues.detail(ref, "model-parameter",
                    row.modelParamKey(), TcAiToolValues.parameter(row), conditions)));
            fact.secsMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "secs-message",
                    row.secsMsgKey(), TcAiToolValues.secs(row), conditions)));
            fact.socketMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "socket-message",
                    row.socketMsgKey(), TcAiToolValues.socket(row), conditions)));
            fact.mesMessages().forEach(row -> items.add(TcAiToolValues.detail(ref, "mes-message",
                    row.mesMsgKey(), TcAiToolValues.mes(row), conditions)));
        }
        return TcAiToolResults.of(items.isEmpty() ? AiToolResult.Status.EMPTY : AiToolResult.Status.SUCCESS, items, List.of());
    }
}
