package com.nori.tc.ui.adapters.web.config;

import com.nori.tc.ui.adapters.web.ai.TcAiIdentityResolver;
import com.nori.tc.ui.adapters.web.ai.TcAiAccessDecisionProvider;
import com.nori.tc.ui.adapters.web.ai.TcAiToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiMessageToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiLogToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiTraceToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiCodeToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiFleetToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiDeployToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiRecoveryToolConfiguration;
import com.nori.tc.ui.adapters.web.ai.TcAiModelChangeToolConfiguration;
import com.nori.tc.ui.adapters.web.application.admin.GroupAdminAssembler;
import com.nori.tc.ui.adapters.web.application.admin.GroupAdminFacade;
import com.nori.tc.ui.adapters.web.application.admin.PermissionAdminAssembler;
import com.nori.tc.ui.adapters.web.application.admin.PermissionAdminFacade;
import com.nori.tc.ui.adapters.web.application.admin.UserAdminAssembler;
import com.nori.tc.ui.adapters.web.application.admin.UserAdminFacade;
import com.nori.tc.ui.adapters.web.controller.AsyncResultController;
import com.nori.tc.ui.adapters.web.controller.CoordinationAdminController;
import com.nori.tc.ui.adapters.web.controller.AuthController;
import com.nori.tc.ui.adapters.web.controller.BusinessAppAssignmentController;
import com.nori.tc.ui.adapters.web.controller.CommLogController;
import com.nori.tc.ui.adapters.web.controller.DeployController;
import com.nori.tc.ui.adapters.web.controller.DeployScenarioAdminController;
import com.nori.tc.ui.adapters.web.controller.DlqController;
import com.nori.tc.ui.adapters.web.controller.EqpController;
import com.nori.tc.ui.adapters.web.controller.EqpParamController;
import com.nori.tc.ui.adapters.web.controller.GatewayShardLeaseController;
import com.nori.tc.ui.adapters.web.controller.GroupController;
import com.nori.tc.ui.adapters.web.controller.LineController;
import com.nori.tc.ui.adapters.web.controller.LiveMapController;
import com.nori.tc.ui.adapters.web.controller.LiveMapLayoutController;
import com.nori.tc.ui.adapters.web.controller.ModelBranchController;
import com.nori.tc.ui.adapters.web.controller.ModelDetailController;
import com.nori.tc.ui.adapters.web.controller.ModelFlowController;
import com.nori.tc.ui.adapters.web.controller.ModelProposalController;
import com.nori.tc.ui.adapters.web.controller.ModelMutationController;
import com.nori.tc.ui.adapters.web.controller.ModelQueryController;
import com.nori.tc.ui.adapters.web.controller.PermissionController;
import com.nori.tc.ui.adapters.web.controller.RuntimeInstanceController;
import com.nori.tc.ui.adapters.web.controller.UserController;
import com.nori.tc.ui.adapters.web.controller.support.UiApiExceptionHandler;
import com.nori.tc.ui.adapters.web.controller.support.UiAuthCookieFactory;
import com.nori.tc.ui.adapters.web.security.BcryptPasswordVerifier;
import com.nori.tc.ui.adapters.web.security.UiApiPermissionCache;
import com.nori.tc.ui.adapters.web.security.UiAuthenticationEntryPoint;
import com.nori.tc.ui.adapters.web.security.UiPrivilegeEscalationGuard;
import com.nori.tc.ui.adapters.web.security.UiSecurityConfig;
import com.nori.tc.ui.adapters.web.security.UiTokenAuthenticationFilter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * UI Web adapter bean graph를 명시적으로 고정합니다.
 */
@Configuration(proxyBeanMethods = false)
@Import({
        TcAiIdentityResolver.class,
        TcAiAccessDecisionProvider.class,
        TcAiToolConfiguration.class,
        TcAiMessageToolConfiguration.class,
        TcAiLogToolConfiguration.class,
        TcAiTraceToolConfiguration.class,
        TcAiCodeToolConfiguration.class,
        TcAiFleetToolConfiguration.class,
        TcAiDeployToolConfiguration.class,
        TcAiRecoveryToolConfiguration.class,
        TcAiModelChangeToolConfiguration.class,
        UiSimulatorConfiguration.class,
        UiSecurityPolicyConfiguration.class,
        OpenApiInfoConfig.class,
        GroupAdminAssembler.class,
        GroupAdminFacade.class,
        PermissionAdminAssembler.class,
        PermissionAdminFacade.class,
        UserAdminAssembler.class,
        UserAdminFacade.class,
        AsyncResultController.class,
        CoordinationAdminController.class,
        AuthController.class,
        BusinessAppAssignmentController.class,
        CommLogController.class,
        DeployController.class,
        DeployScenarioAdminController.class,
        DlqController.class,
        EqpController.class,
        EqpParamController.class,
        GatewayShardLeaseController.class,
        GroupController.class,
        LineController.class,
        LiveMapController.class,
        LiveMapLayoutController.class,
        ModelBranchController.class,
        ModelDetailController.class,
        ModelFlowController.class,
        ModelProposalController.class,
        ModelMutationController.class,
        ModelQueryController.class,
        PermissionController.class,
        RuntimeInstanceController.class,
        UserController.class,
        UiApiExceptionHandler.class,
        UiAuthCookieFactory.class,
        BcryptPasswordVerifier.class,
        UiApiPermissionCache.class,
        UiAuthenticationEntryPoint.class,
        UiPrivilegeEscalationGuard.class,
        UiSecurityConfig.class,
        UiTokenAuthenticationFilter.class
})
public class UiWebAdapterModuleConfiguration {
}
